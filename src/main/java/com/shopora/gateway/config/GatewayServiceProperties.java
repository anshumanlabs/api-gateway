package com.shopora.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "gateway.service")
public record GatewayServiceProperties(
        String productCatalog,
        String user,
        String order,
        String payment,
        String cardValidation
) {}
