package me.deivid.crypto_price_alert.client;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import me.deivid.crypto_price_alert.dto.BinanceDTO;
import me.deivid.crypto_price_alert.dto.PriceQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.Duration;

/**
 * Responsabilidade única: buscar a cotação atual de um símbolo na Binance via REST.
 * Motivo para mudar: a API REST da Binance.
 *
 * Desde a etapa 4 é a RESERVA: o preço normalmente vem do WebSocket (BinancePriceStream),
 * e esta consulta só acontece quando não há preço recente dele.
 */
@Component
public class BinancePriceClient {

    private static final Logger logger = LoggerFactory.getLogger(BinancePriceClient.class);

    private static final String URL_TICKER = "https://api.binance.com/api/v3/ticker/price?symbol=";

    // Mesma janela de estatística usada no timer do ciclo (ver BinanceTask)
    private static final Duration JANELA_ESTATISTICA = Duration.ofMinutes(30);
    private static final int BUFFERS_ESTATISTICA = 3;

    private final RestTemplate restTemplate;
    private final MeterRegistry meterRegistry;

    public BinancePriceClient(RestTemplate restTemplate, MeterRegistry meterRegistry) {
        this.restTemplate = restTemplate;
        this.meterRegistry = meterRegistry;
    }

    public PriceQuote buscarCotacao(String symbol) {
        BinanceDTO responseBinance = fetchTimer(symbol)
                .record(() -> restTemplate.getForObject(URL_TICKER + symbol, BinanceDTO.class));

        BigDecimal priceCurrent = new BigDecimal(responseBinance.getPrice());
        String symbolCurrent = responseBinance.getSymbol();
        logger.info("Informações recebidas da Binance, Preço: {} e Moeda: {}", priceCurrent, symbolCurrent);

        return new PriceQuote(symbolCurrent, priceCurrent);
    }

    private Timer fetchTimer(String symbol) {
        // register() devolve o timer já existente quando nome + tags se repetem
        return Timer.builder("crypto.binance.fetch")
                .description("Tempo da requisição REST à Binance, por símbolo")
                .tag("symbol", symbol)
                .publishPercentiles(0.5, 0.95, 0.99)
                .distributionStatisticExpiry(JANELA_ESTATISTICA)
                .distributionStatisticBufferLength(BUFFERS_ESTATISTICA)
                .register(meterRegistry);
    }
}
