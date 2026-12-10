package me.deivid.crypto_price_alert.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import me.deivid.crypto_price_alert.client.BinancePriceClient;
import me.deivid.crypto_price_alert.dto.PriceQuote;
import me.deivid.crypto_price_alert.model.UserAlert;
import me.deivid.crypto_price_alert.repository.UserAlertRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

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
    private final MeterRegistry meterRegistry;
    private final Executor quoteExecutor;
    private final Timer cycleTimer;

    // Construtor usado pelo Spring: as consultas rodam em virtual threads (Java 21).
    // Cada consulta passa quase todo o tempo esperando a rede, que é o caso ideal
    // para virtual threads: uma thread por requisição, sem pool para dimensionar.
    @Autowired
    public BinanceTask(
            UserAlertRepository userAlertRepository,
            BinancePriceClient priceClient,
            AlertTriggerService alertTriggerService,
            PriceHistoryService priceHistoryService,
            MeterRegistry meterRegistry
    ) {
        this(userAlertRepository, priceClient, alertTriggerService, priceHistoryService, meterRegistry,
                Executors.newVirtualThreadPerTaskExecutor());
    }

    // Construtor que recebe o executor: permite trocar a estratégia de execução (ex.: nos testes).
    BinanceTask(
            UserAlertRepository userAlertRepository,
            BinancePriceClient priceClient,
            AlertTriggerService alertTriggerService,
            PriceHistoryService priceHistoryService,
            MeterRegistry meterRegistry,
            Executor quoteExecutor
    ) {
        this.userAlertRepository = userAlertRepository;
        this.priceClient = priceClient;
        this.alertTriggerService = alertTriggerService;
        this.priceHistoryService = priceHistoryService;
        this.meterRegistry = meterRegistry;
        this.quoteExecutor = quoteExecutor;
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

        // 1. Dispara TODAS as consultas ao mesmo tempo (a parte lenta: rede).
        //    LinkedHashMap mantém a ordem original dos símbolos.
        Map<String, CompletableFuture<PriceQuote>> consultas = new LinkedHashMap<>();
        for (String symbol : symbols) {
            consultas.put(symbol, CompletableFuture.supplyAsync(() -> priceClient.buscarCotacao(symbol), quoteExecutor));
        }

        // 2. Processa os resultados na ordem original, um de cada vez (a parte rápida).
        //    join() espera só o que ainda não terminou; os outros já estão prontos.
        for (Map.Entry<String, CompletableFuture<PriceQuote>> consulta : consultas.entrySet()) {
            PriceQuote quote;
            try {
                quote = consulta.getValue().join();
            } catch (CompletionException e) {
                // Falha em um símbolo não derruba o ciclo: os outros seguem normalmente.
                falhasNaConsulta(consulta.getKey()).increment();
                logger.error("Falha ao consultar {} na Binance, símbolo ignorado neste ciclo: {}",
                        consulta.getKey(), e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
                continue;
            }
            alertTriggerService.processar(quote, alerts);
            priceHistoryService.registrar(quote);
        }
    }

    private Counter falhasNaConsulta(String symbol) {
        return Counter.builder("crypto.binance.fetch.errors")
                .description("Consultas à Binance que falharam, por símbolo")
                .tag("symbol", symbol)
                .register(meterRegistry);
    }
}
