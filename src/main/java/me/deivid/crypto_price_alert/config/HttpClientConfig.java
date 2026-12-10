package me.deivid.crypto_price_alert.config;

import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

@Configuration
public class HttpClientConfig {

    // O RestTemplate vira um bean injetável (antes era "new RestTemplate()" dentro do BinanceTask).
    // Assim ele pode ser trocado nos testes e configurado num lugar só.
    //
    // Timeouts: sem eles, uma requisição travada esperaria para sempre e seguraria o ciclo
    // inteiro (o próximo ciclo só começa quando o atual termina).
    @Bean
    public RestTemplate restTemplate(RestTemplateBuilder builder) {
        return builder
                .connectTimeout(Duration.ofSeconds(2))
                .readTimeout(Duration.ofSeconds(5))
                .build();
    }
}
