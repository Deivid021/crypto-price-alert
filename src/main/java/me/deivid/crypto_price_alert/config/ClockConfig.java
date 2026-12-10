package me.deivid.crypto_price_alert.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

/**
 * Relógio injetável: o código pergunta "que horas são?" para este bean em vez de
 * chamar Instant.now() direto. Nos testes, trocamos por um relógio controlado.
 */
@Configuration
public class ClockConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
