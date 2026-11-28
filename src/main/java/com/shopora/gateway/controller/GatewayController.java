package com.shopora.gateway.controller;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;

import com.shopora.gateway.config.GatewayServiceProperties;

import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api")
public class GatewayController {

  private final WebClient webClient;
  private final GatewayServiceProperties services;

  private static final Pattern PUBLIC_PRODUCTS =
      Pattern.compile("^/api/products(?:/\\d+)?$");

  public GatewayController(
      WebClient.Builder webClientBuilder,
      GatewayServiceProperties services) {
    this.webClient = webClientBuilder.build();
    this.services = services;
  }

  @RequestMapping(
      value = "/**",
      method = {
        RequestMethod.GET,
        RequestMethod.POST,
        RequestMethod.PUT,
        RequestMethod.PATCH,
        RequestMethod.DELETE,
        RequestMethod.OPTIONS,
        RequestMethod.HEAD
      })
  public Mono<ResponseEntity<byte[]>> proxy(ServerHttpRequest request) {
    String path = request.getURI().getPath();

    if (request.getMethod() == HttpMethod.OPTIONS) {
      return forwardRequest(request, path, null);
    }

    if (path.startsWith("/api/v1/auth/register")
        || path.startsWith("/api/v1/auth/login")
        || path.startsWith("/api/v1/auth/validate")) {
      return forwardRequest(request, path, null);
    }

    if (isPublicEndpoint(path, request.getMethod())) {
      return forwardRequest(request, path, null);
    }

    String authHeader = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);

    if (authHeader == null || !authHeader.startsWith("Bearer ")) {
      return Mono.just(
          ResponseEntity.status(401)
              .body("Missing or invalid Authorization header".getBytes(StandardCharsets.UTF_8)));
    }

    String token = authHeader.substring(7);

    return validateToken(token)
        .flatMap(validation -> {
          if (!Boolean.TRUE.equals(validation.valid())) {
            return Mono.just(
                ResponseEntity.status(401)
                    .body("Invalid or expired token".getBytes(StandardCharsets.UTF_8)));
          }

          return forwardRequest(request, path, validation);
        })
        .onErrorResume(ex ->
            Mono.just(
                ResponseEntity.status(401)
                    .body("Token validation failed".getBytes(StandardCharsets.UTF_8))));
  }

  private boolean isPublicEndpoint(String path, HttpMethod method) {
    // Bulk product lookup is intentionally not public.
    return method == HttpMethod.GET
        && PUBLIC_PRODUCTS.matcher(path).matches();
  }

  private Mono<ResponseEntity<byte[]>> forwardRequest(
      ServerHttpRequest request,
      String path,
      TokenValidation validation) {

    String base = baseUrlFor(path);

    if (base == null) {
      return Mono.just(ResponseEntity.notFound().build());
    }

    URI targetUri =
        UriComponentsBuilder.fromUriString(base)
            .path(path)
            .query(request.getURI().getQuery() == null
                ? ""
                : request.getURI().getQuery())
            .build(true)
            .toUri();

    HttpHeaders headers = new HttpHeaders();

    request.getHeaders().forEach((name, values) -> {
      if (isHopByHop(name) || isTrustedOnlyHeader(name)) {
        return;
      }

      values.forEach(value -> headers.add(name, value));
    });

    // Identity headers are created only from a validated token.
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
        .flatMap(body ->
            webClient.method(request.getMethod())
                .uri(targetUri)
                .headers(outgoing -> outgoing.addAll(headers))
                .bodyValue(body)
                .exchangeToMono(this::forwardResponse))
        .onErrorResume(ex ->
            Mono.just(
                ResponseEntity.status(502)
                    .body(("Gateway error: " + ex.getMessage()).getBytes(StandardCharsets.UTF_8))));
  }

  private Mono<TokenValidation> validateToken(String token) {
    return webClient.post()
        .uri(services.user() + "/api/v1/auth/validate")
        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
        .exchangeToMono(response -> {
          if (response.statusCode().is2xxSuccessful()) {
            return response.bodyToMono(AuthValidationResponse.class)
                .map(result -> new TokenValidation(
                    result.valid(),
                    result.userId(),
                    result.email(),
                    result.role()));
          }

          return Mono.just(new TokenValidation(false, null, null, null));
        });
  }

  private Mono<ResponseEntity<byte[]>> forwardResponse(ClientResponse response) {
    HttpStatusCode statusCode = response.statusCode();
    HttpHeaders headers = new HttpHeaders();

    response.headers().asHttpHeaders().forEach(
        (name, values) -> values.forEach(value -> headers.add(name, value)));

    headers.remove(HttpHeaders.CONTENT_LENGTH);
    headers.remove(HttpHeaders.TRANSFER_ENCODING);

    return response.bodyToMono(byte[].class)
        .defaultIfEmpty(new byte[0])
        .map(body -> ResponseEntity.status(statusCode)
            .headers(headers)
            .contentType(contentType(headers.getContentType()))
            .body(body));
  }

  private String baseUrlFor(String path) {
    if (path.startsWith("/api/products")) {
      return services.productCatalog();
    }

    if (path.startsWith("/api/v1/auth")
        || path.startsWith("/api/users")
        || path.startsWith("/api/addresses")) {
      return services.user();
    }

    if (path.startsWith("/api/orders")
        || path.startsWith("/api/cart")) {
      return services.order();
    }

    if (path.startsWith("/api/payments")) {
      return services.payment();
    }

    if (path.startsWith("/api/cards")) {
      return services.cardValidation();
    }

    return null;
  }

  private boolean isTrustedOnlyHeader(String name) {
    return switch (name.toLowerCase()) {
      case "x-user-id",
          "x-user-role",
          "x-user-email",
          "x-internal-secret" -> true;
      default -> false;
    };
  }

  private boolean isHopByHop(String name) {
    return switch (name.toLowerCase()) {
      case "connection",
          "keep-alive",
          "proxy-authenticate",
          "proxy-authorization",
          "te",
          "trailers",
          "transfer-encoding",
          "upgrade" -> true;
      default -> false;
    };
  }

  private MediaType contentType(MediaType mediaType) {
    return mediaType == null ? MediaType.APPLICATION_JSON : mediaType;
  }

  private record TokenValidation(
      boolean valid,
      String userId,
      String email,
      String role) {}

  private record AuthValidationResponse(
      boolean valid,
      String userId,
      String email,
      String role) {}
}