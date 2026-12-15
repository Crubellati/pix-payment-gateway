package com.crubellati.pixgateway.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Contact;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
public class CoreConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public OpenAPI pixGatewayOpenAPI() {
        return new OpenAPI()
                .info(new Info()
                        .title("Pix Payment Gateway API")
                        .version("1.0.0")
                        .description("""
                                Motor de transações Pix com processamento assíncrono de webhooks, idempotência,
                                transactional outbox, retry com backoff, Dead Letter Queue, Circuit Breaker,
                                assinatura HMAC, JWT e rate limiting.
                                """)
                        .contact(new Contact().name("Ricardo Crubellati").url("https://github.com/Crubellati"))
                        .license(new License().name("MIT")))
                .components(new Components()
                        .addSecuritySchemes("bearerAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("JWT"))
                        .addSecuritySchemes("apiKeyAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-API-Key")))
                .addSecurityItem(new SecurityRequirement().addList("bearerAuth"));
    }
}
