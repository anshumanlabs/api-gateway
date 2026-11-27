package com.shopora.gateway.controller;

import com.shopora.gateway.config.GatewayServiceProperties;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api")
public class GatewayController {
    private final WebClient webClient;
    private final GatewayServiceProperties services;

    // Public endpoints: readable by anyone without authentication
    private static final Pattern PUBLIC_PRODUCTS = Pattern.compile("^/api/products(/.*)?$");

    public GatewayController(WebClient.Builder webClientBuilder, GatewayServiceProperties services) {
        this.webClient = webClientBuilder.build();
        this.services = services;
    }

    @RequestMapping(value = "/**", method = {
            RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT,
            RequestMethod.PATCH, RequestMethod.DELETE, RequestMethod.OPTIONS,
            RequestMethod.HEAD
    })
    public Mono<ResponseEntity<byte[]>> proxy(ServerHttpRequest request) {
        String path = request.getURI().getPath();

        // Auth endpoints (login, register, validate) are always open
        if (path.startsWith("/api/v1/auth")) {
            return forwardRequest(request, path, null);
        }

        // CORS preflight requests carry no auth header - let them through
        if (request.getMethod() == HttpMethod.OPTIONS) {
            return forwardRequest(request, path, null);
        }

        // Public endpoints: catalog browsing requires no authentication
        if (isPublicEndpoint(path, request.getMethod())) {
            return forwardRequest(request, path, null);
        }

        // Private endpoints: require a valid bearer token
        String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return Mono.just(ResponseEntity.status(401)
                    .body("Missing or invalid Authorization header".getBytes(StandardCharsets.UTF_8)));
        }

        String token = authHeader.substring(7);

        return validateToken(token)
                .flatMap(validation -> {
                    if (!Boolean.TRUE.equals(validation.valid())) {
                        return Mono.just(ResponseEntity.status(401)
                                .body("Invalid or expired token".getBytes(StandardCharsets.UTF_8)));
                    }
                    return forwardRequest(request, path, validation);
                })
                .onErrorResume(ex ->
                        Mono.just(ResponseEntity.status(401)
                                .body("Token validation failed".getBytes(StandardCharsets.UTF_8))));
    }

    private boolean isPublicEndpoint(String path, HttpMethod method) {
        // GET /api/products and GET /api/products/{id} are publicly readable
        return method == HttpMethod.GET && PUBLIC_PRODUCTS.matcher(path).matches();
    }

    private Mono<ResponseEntity<byte[]>> forwardRequest(
            ServerHttpRequest request,
            String path,
            TokenValidation validation
    ) {
        String base = baseUrlFor(path);
        if (base == null) {
            return Mono.just(ResponseEntity.notFound().build());
        }

        URI targetUri = UriComponentsBuilder.fromUriString(base)
                .path(path)
                .query(request.getURI().getQuery() == null ? "" : request.getURI().getQuery())
                .build(true)
                .toUri();

        HttpHeaders headers = new HttpHeaders();
        request.getHeaders().forEach((name, values) -> {
            if (isHopByHop(name)) return;
            values.forEach(value -> headers.add(name, value));
        });

        // Inject user identity headers from validated token (null for public endpoints)
        if (validation != null) {
            headers.set("X-User-Id", validation.userId());
            headers.set("X-User-Role", validation.role());
            headers.set("X-User-Email", validation.email());
        }

        return DataBufferUtils.join(request.getBody())
                .map(dataBuffer -> {
                    byte[] bytes = new byte[dataBuffer.readableByteCount()];
                    dataBuffer.read(bytes);
                    DataBufferUtils.release(dataBuffer);
                    return bytes;
                })
                .defaultIfEmpty(new byte[0])
                .flatMap(body -> webClient.method(request.getMethod())
                        .uri(targetUri)
                        .headers(h -> h.addAll(headers))
                        .bodyValue(body)
                        .exchangeToMono(this::forwardResponse))
                .onErrorResume(ex ->
                        Mono.just(ResponseEntity.status(502)
                                .body(("Gateway error: " + ex.getMessage()).getBytes())));
    }

    private Mono<TokenValidation> validateToken(String token) {
        return webClient.post()
                .uri(services.user() + "/api/v1/auth/validate")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .exchangeToMono(response -> {
                    if (response.statusCode().is2xxSuccessful()) {
                        return response.bodyToMono(AuthValidationResponse.class)
                                .map(r -> new TokenValidation(
                                        r.valid(),
                                        r.userId(),
                                        r.email(),
                                        r.role()
                                ));
                    }
                    return response.bodyToMono(String.class)
                            .flatMap(body -> Mono.just(new TokenValidation(false, null, null, null)));
                });
    }

    private Mono<ResponseEntity<byte[]>> forwardResponse(ClientResponse clientResponse) {
        HttpStatusCode statusCode = clientResponse.statusCode();
        HttpHeaders out = new HttpHeaders();
        clientResponse.headers().asHttpHeaders().forEach((name, values) ->
                values.forEach(v -> out.add(name, v)));
        out.remove(HttpHeaders.CONTENT_LENGTH);
        out.remove(HttpHeaders.TRANSFER_ENCODING);

        return clientResponse.bodyToMono(byte[].class)
                .defaultIfEmpty(new byte[0])
                .map(body -> {
                    if (statusCode.isError()) {
                        return ResponseEntity.status(statusCode)
                                .headers(out)
                                .body(("Gateway error: " + new String(body, StandardCharsets.UTF_8)).getBytes());
                    }
                    return ResponseEntity.status(statusCode)
                            .headers(out)
                            .contentType(contentType(out.getContentType()))
                            .body(body);
                });
    }

    private String baseUrlFor(String path) {
        if (path.startsWith("/api/products")) return services.productCatalog();
        if (path.startsWith("/api/v1/auth")) return services.user();
        if (path.startsWith("/api/orders") || path.startsWith("/api/cart")) return services.order();
        if (path.startsWith("/api/payments")) return services.payment();
        if (path.startsWith("/api/cards")) return services.cardValidation();
        return null;
    }

    private boolean isHopByHop(String name) {
        switch (name.toLowerCase()) {
            case "connection": case "keep-alive": case "proxy-authenticate":
            case "proxy-authorization": case "te": case "trailers":
            case "transfer-encoding": case "upgrade":
                return true;
            default:
                return false;
        }
    }

    private MediaType contentType(MediaType mt) {
        return mt == null ? MediaType.APPLICATION_JSON : mt;
    }

    private record TokenValidation(
            boolean valid,
            String userId,
            String email,
            String role
    ) {}

    private record AuthValidationResponse(
            boolean valid,
            String userId,
            String email,
            String role
    ) {}
}
