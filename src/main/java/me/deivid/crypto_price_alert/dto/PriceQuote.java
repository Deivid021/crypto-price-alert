package me.deivid.crypto_price_alert.dto;

import java.math.BigDecimal;

/**
 * Cotação de um símbolo em um instante, independente da fonte (REST hoje, WebSocket depois).
 * É o "contrato" entre quem coleta o preço e quem processa.
 */
public record PriceQuote(String symbol, BigDecimal price) {
}
