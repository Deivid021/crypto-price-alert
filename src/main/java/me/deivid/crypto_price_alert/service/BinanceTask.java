package me.deivid.crypto_price_alert.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import me.deivid.crypto_price_alert.client.BinancePriceClient;
import me.deivid.crypto_price_alert.dto.PriceQuote;
import me.deivid.crypto_price_alert.model.UserAlert;
import me.deivid.crypto_price_alert.repository.UserAlertRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Orquestrador do ciclo: só define a ORDEM dos passos, cada passo é de outra classe.
 * Motivo para mudar: o agendamento ou a sequência do ciclo.
 */
@Component
public class BinanceTask {

    private static final Logger logger = LoggerFactory.getLogger(BinanceTask.class);

    // Janela das estatísticas de percentil/máximo dos timers: o Micrometer guarda
    // 3 buffers que giram a cada 10 min, então os percentis cobrem os últimos 20-30 min.
    private static final Duration JANELA_ESTATISTICA = Duration.ofMinutes(30);
    private static final int BUFFERS_ESTATISTICA = 3;

    private final UserAlertRepository userAlertRepository;
    private final BinancePriceClient priceClient;
    private final AlertTriggerService alertTriggerService;
    private final PriceHistoryService priceHistoryService;
    private final Timer cycleTimer;

    public BinanceTask(
            UserAlertRepository userAlertRepository,
            BinancePriceClient priceClient,
            AlertTriggerService alertTriggerService,
            PriceHistoryService priceHistoryService,
            MeterRegistry meterRegistry
    ) {
        this.userAlertRepository = userAlertRepository;
        this.priceClient = priceClient;
        this.alertTriggerService = alertTriggerService;
        this.priceHistoryService = priceHistoryService;
        this.cycleTimer = Timer.builder("crypto.cycle.duration")
                .description("Tempo total de um ciclo: buscar alertas, consultar a Binance e processar todas as cotações")
                .publishPercentiles(0.5, 0.95, 0.99)
                .distributionStatisticExpiry(JANELA_ESTATISTICA)
                .distributionStatisticBufferLength(BUFFERS_ESTATISTICA)
                .register(meterRegistry);
    }

    @Scheduled(fixedRate = 10000)
    public void executeTask() {
        cycleTimer.record(this::consultarEProcessarCotacoes);
    }

    private void consultarEProcessarCotacoes() {

        logger.info("Iniciando consulta na Binance");

        List<UserAlert> alerts = userAlertRepository.findByActiveTrue();

        List<String> symbols = alerts.stream()
                                    .map(UserAlert::getSymbol)
                                    .distinct()
                                    .toList();

        for (String symbol : symbols) {
            PriceQuote quote = priceClient.buscarCotacao(symbol);
            alertTriggerService.processar(quote, alerts);
            priceHistoryService.registrar(quote);
        }
    }
}
