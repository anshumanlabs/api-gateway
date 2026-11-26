package com.shopora.gateway.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

@Configuration
@EnableConfigurationProperties(GatewayServiceProperties.class)
public class GatewayConfig {
    @Bean
    public RestTemplate gatewayRestTemplate() {
        return new RestTemplate();
    }
}
