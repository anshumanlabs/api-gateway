package com.shopora.gateway.controller;

import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;
import com.shopora.gateway.config.GatewayServiceProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Enumeration;

@RestController
@RequestMapping("/api")
public class GatewayController {
    private final RestTemplate restTemplate;
    private final GatewayServiceProperties services;

    public GatewayController(RestTemplate restTemplate, GatewayServiceProperties services) {
        this.restTemplate = restTemplate;
        this.services = services;
    }

    @RequestMapping(value = "/**", method = {
            RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT,
            RequestMethod.PATCH, RequestMethod.DELETE, RequestMethod.OPTIONS,
            RequestMethod.HEAD
    })
    public ResponseEntity<?> proxy(HttpServletRequest request,
                                   @RequestBody(required = false) byte[] body) {
        // Forward the full request URI (including /api) downstream; each
        // service's controllers are mapped under /api/...
        String path = request.getRequestURI();
        String base = baseUrlFor(path);
        if (base == null) {
            return ResponseEntity.notFound().build();
        }

        URI targetUri = UriComponentsBuilder.fromUriString(base)
                .path(path)
                .query(request.getQueryString() == null ? "" : request.getQueryString())
                .build(true)
                .toUri();

        HttpHeaders headers = new HttpHeaders();
        Enumeration<String> names = request.getHeaderNames();
        while (names != null && names.hasMoreElements()) {
            String name = names.nextElement();
            if (isHopByHop(name)) continue;
            Enumeration<String> values = request.getHeaders(name);
            while (values != null && values.hasMoreElements()) {
                headers.add(name, values.nextElement());
            }
        }

        HttpEntity<byte[]> entity = new HttpEntity<>(body, headers);
        MediaType contentType = contentType(request);

        try {
            ResponseEntity<byte[]> response = restTemplate.exchange(
                    targetUri, HttpMethod.valueOf(request.getMethod()), entity, byte[].class);

            HttpHeaders out = new HttpHeaders();
            response.getHeaders().forEach((name, values) ->
                    values.forEach(v -> out.add(name, v)));
            out.remove(HttpHeaders.CONTENT_LENGTH);
            out.remove(HttpHeaders.TRANSFER_ENCODING);

            return ResponseEntity.status(response.getStatusCode())
                    .headers(out)
                    .contentType(contentType(response.getHeaders().getContentType()))
                    .body(response.getBody());
        } catch (RestClientException ex) {
            return ResponseEntity.status(502)
                    .body(("Gateway error: " + ex.getMessage()).getBytes());
        }
    }

    private String resolvePath(HttpServletRequest request) {
        return request.getRequestURI();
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

    private MediaType contentType(HttpServletRequest request) {
        String ct = request.getContentType();
        return ct == null ? MediaType.APPLICATION_JSON : MediaType.parseMediaType(ct);
    }

    private MediaType contentType(org.springframework.http.MediaType mt) {
        return mt == null ? MediaType.APPLICATION_JSON : mt;
    }
}
