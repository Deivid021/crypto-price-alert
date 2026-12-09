package me.deivid.crypto_price_alert.config;

import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

@Configuration
public class HttpClientConfig {

    // O RestTemplate vira um bean injetável (antes era "new RestTemplate()" dentro do BinanceTask).
    // Assim ele pode ser trocado nos testes e configurado num lugar só (timeouts, por exemplo).
    @Bean
    public RestTemplate restTemplate(RestTemplateBuilder builder) {
        return builder.build();
    }
}
