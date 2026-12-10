package me.deivid.crypto_price_alert.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import me.deivid.crypto_price_alert.coordination.LeaderLease;
import me.deivid.crypto_price_alert.dto.PriceQuote;
import me.deivid.crypto_price_alert.model.UserAlert;
import me.deivid.crypto_price_alert.repository.UserAlertRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * Orquestrador do ciclo: só define a ORDEM dos passos, cada passo é de outra classe.
 * Motivo para mudar: o agendamento ou a sequência do ciclo.
 *
 * Coleta, processamento e distribuição estão desacoplados:
 * - coleta: o WebSocket recebe preços continuamente, fora do ciclo (BinancePriceStream);
 * - processamento: este ciclo, a cada 1s, avalia os alertas com o último preço recebido;
 * - distribuição: o e-mail de quem teve o alerta disparado (AlertTriggerService).
 *
 * Várias instâncias: todas rodam este agendamento, mas só a LÍDER (LeaderLease) processa.
 * As outras pulam o ciclo e ficam de reserva, sem WebSocket aberto. A API REST continua
 * atendendo em todas: ela não tem estado e pode escalar à vontade.
 */
@Component
public class BinanceTask {

    private static final Logger logger = LoggerFactory.getLogger(BinanceTask.class);

    // Janela das estatísticas de percentil/máximo dos timers: o Micrometer guarda
    // 3 buffers que giram a cada 10 min, então os percentis cobrem os últimos 20-30 min.
    private static final Duration JANELA_ESTATISTICA = Duration.ofMinutes(30);
    private static final int BUFFERS_ESTATISTICA = 3;

    private final UserAlertRepository userAlertRepository;
    private final PriceFeedService priceFeed;
    private final AlertTriggerService alertTriggerService;
    private final PriceHistoryService priceHistoryService;
    private final LeaderLease leaderLease;
    private final MeterRegistry meterRegistry;
    private final Timer cycleTimer;
    private boolean eraLider;   // só a thread do agendador usa

    public BinanceTask(
            UserAlertRepository userAlertRepository,
            PriceFeedService priceFeed,
            AlertTriggerService alertTriggerService,
            PriceHistoryService priceHistoryService,
            LeaderLease leaderLease,
            MeterRegistry meterRegistry
    ) {
        this.userAlertRepository = userAlertRepository;
        this.priceFeed = priceFeed;
        this.alertTriggerService = alertTriggerService;
        this.priceHistoryService = priceHistoryService;
        this.leaderLease = leaderLease;
        this.meterRegistry = meterRegistry;
        this.cycleTimer = Timer.builder("crypto.cycle.duration")
                .description("Tempo total de um ciclo: buscar alertas, obter as cotações e processar todas elas")
                .publishPercentiles(0.5, 0.95, 0.99)
                .distributionStatisticExpiry(JANELA_ESTATISTICA)
                .distributionStatisticBufferLength(BUFFERS_ESTATISTICA)
                .register(meterRegistry);
    }

    // Antes era a cada 10s porque cada ciclo custava ~10 requisições REST.
    // Com os preços chegando pelo WebSocket, o ciclo não usa rede e pode rodar a cada 1s.
    @Scheduled(fixedRateString = "${crypto.cycle.interval-ms:1000}")
    public void executeTask() {
        if (!assumirOuManterLideranca()) {
            return;   // outra instância é a líder: ela processa
        }
        cycleTimer.record(this::processarCotacoes);
    }

    private boolean assumirOuManterLideranca() {
        boolean lider = leaderLease.tentarLiderar();
        if (eraLider && !lider) {
            // Quem não é líder não coleta: fecha o WebSocket e descarta os preços em memória.
            priceFeed.pausar();
        }
        eraLider = lider;
        return lider;
    }

    private void processarCotacoes() {

        logger.debug("Iniciando ciclo de processamento das cotações");

        List<UserAlert> alerts = userAlertRepository.findByActiveTrue();

        List<String> symbols = alerts.stream()
                                    .map(UserAlert::getSymbol)
                                    .distinct()
                                    .toList();

        // 1. Obtém as cotações: do WebSocket quando há preço recente, senão via REST em paralelo.
        //    O mapa vem na ordem original dos símbolos.
        Map<String, CompletableFuture<PriceQuote>> cotacoes = priceFeed.cotacoes(symbols);

        // 2. Processa os resultados na ordem original, um de cada vez (a parte rápida).
        //    join() espera só o que ainda não terminou; os outros já estão prontos.
        for (Map.Entry<String, CompletableFuture<PriceQuote>> cotacao : cotacoes.entrySet()) {
            // Confere (e renova) a liderança antes de cada símbolo, porque processar tem efeito
            // colateral (e-mail). Se o ciclo demorar mais que o prazo do lease (REST lento, SMTP lento),
            // outra instância pode ter assumido: aí paramos aqui e o resto fica com ela.
            if (!leaderLease.tentarLiderar()) {
                logger.warn("Liderança perdida no meio do ciclo; {} e os seguintes ficam para a nova líder", cotacao.getKey());
                return;
            }
            PriceQuote quote;
            try {
                quote = cotacao.getValue().join();
            } catch (CompletionException e) {
                // Falha em um símbolo não derruba o ciclo: os outros seguem normalmente.
                falhasNaConsulta(cotacao.getKey()).increment();
                logger.error("Falha ao consultar {} na Binance, símbolo ignorado neste ciclo: {}",
                        cotacao.getKey(), e.getCause() != null ? e.getCause().getMessage() : e.getMessage());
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
