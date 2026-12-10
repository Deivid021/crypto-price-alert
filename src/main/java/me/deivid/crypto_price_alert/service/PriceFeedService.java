package me.deivid.crypto_price_alert.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import me.deivid.crypto_price_alert.client.BinancePriceClient;
import me.deivid.crypto_price_alert.client.BinancePriceStream;
import me.deivid.crypto_price_alert.client.LatestPriceStore;
import me.deivid.crypto_price_alert.client.LatestPriceStore.CotacaoRecente;
import me.deivid.crypto_price_alert.dto.PriceQuote;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Responsabilidade única: entregar a cotação atual de cada símbolo, decidindo DE ONDE ela vem.
 * Motivo para mudar: a estratégia de obtenção de preço.
 *
 * Estratégia: WebSocket primeiro, REST como reserva.
 * - Se o WebSocket tem preço para o símbolo, usa esse preço: zero rede no ciclo.
 * - Senão (WebSocket caído, símbolo recém-assinado que ainda não recebeu preço), consulta via REST,
 *   em paralelo com virtual threads, como na etapa 3.
 */
@Service
public class PriceFeedService {

    private static final Duration JANELA_ESTATISTICA = Duration.ofMinutes(30);
    private static final int BUFFERS_ESTATISTICA = 3;

    private final BinancePriceStream priceStream;
    private final LatestPriceStore latestPrices;
    private final BinancePriceClient restClient;
    private final Duration idadeMaxima;
    private final Executor restExecutor;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final Timer atrasoDoPreco;
    // Horário do evento do último preço usado por símbolo: para medir o atraso só de preços NOVOS.
    private final Map<String, Instant> ultimoEventoUsado = new ConcurrentHashMap<>();

    @Autowired
    public PriceFeedService(
            BinancePriceStream priceStream,
            LatestPriceStore latestPrices,
            BinancePriceClient restClient,
            MeterRegistry meterRegistry,
            Clock clock,
            @Value("${crypto.binance.websocket.max-age:5m}") Duration idadeMaxima
    ) {
        this(priceStream, latestPrices, restClient, meterRegistry, clock, idadeMaxima,
                Executors.newVirtualThreadPerTaskExecutor());
    }

    PriceFeedService(
            BinancePriceStream priceStream,
            LatestPriceStore latestPrices,
            BinancePriceClient restClient,
            MeterRegistry meterRegistry,
            Clock clock,
            Duration idadeMaxima,
            Executor restExecutor
    ) {
        this.priceStream = priceStream;
        this.latestPrices = latestPrices;
        this.restClient = restClient;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        this.idadeMaxima = idadeMaxima;
        this.restExecutor = restExecutor;
        this.atrasoDoPreco = Timer.builder("crypto.price.lag")
                .description("Atraso entre o preço ser gerado na Binance e o ciclo usá-lo pela primeira vez")
                .publishPercentiles(0.5, 0.95, 0.99)
                .distributionStatisticExpiry(JANELA_ESTATISTICA)
                .distributionStatisticBufferLength(BUFFERS_ESTATISTICA)
                .register(meterRegistry);
    }

    /**
     * Uma cotação (futura) por símbolo, na mesma ordem recebida. As que vieram do WebSocket já
     * estão prontas; as do REST completam quando a requisição terminar (ou falham, se ela falhar).
     */
    public Map<String, CompletableFuture<PriceQuote>> cotacoes(List<String> symbols) {
        // Mantém as assinaturas do WebSocket iguais aos símbolos com alerta ativo.
        priceStream.acompanhar(symbols);

        Map<String, CompletableFuture<PriceQuote>> cotacoes = new LinkedHashMap<>();
        for (String symbol : symbols) {
            Optional<CotacaoRecente> recente = latestPrices.recente(symbol, idadeMaxima);
            if (recente.isPresent()) {
                origem("websocket").increment();
                registrarAtrasoSeNovo(symbol, recente.get());
                cotacoes.put(symbol, CompletableFuture.completedFuture(recente.get().quote()));
            } else {
                origem("rest").increment();
                cotacoes.put(symbol, CompletableFuture.supplyAsync(() -> restClient.buscarCotacao(symbol), restExecutor));
            }
        }
        return cotacoes;
    }

    /** Para de coletar: fecha o WebSocket e descarta os preços em memória (instância deixou de ser líder). */
    public void pausar() {
        priceStream.pausar();
        ultimoEventoUsado.clear();
    }

    // Mede do evento na Binance (campo "E") até agora: inclui rede, espera pelo ciclo e tudo no meio.
    // Só conta na primeira vez que o preço é usado; nos ciclos seguintes ele é o mesmo preço, sem mudança.
    // Depende do relógio da máquina estar sincronizado (NTP).
    private void registrarAtrasoSeNovo(String symbol, CotacaoRecente cotacao) {
        Instant anterior = ultimoEventoUsado.put(symbol, cotacao.eventoEm());
        if (!cotacao.eventoEm().equals(anterior)) {
            Duration atraso = Duration.between(cotacao.eventoEm(), clock.instant());
            if (!atraso.isNegative()) {
                atrasoDoPreco.record(atraso);
            }
        }
    }

    private Counter origem(String origem) {
        return Counter.builder("crypto.price.source")
                .description("De onde veio a cotação usada no ciclo: websocket ou rest (reserva)")
                .tag("source", origem)
                .register(meterRegistry);
    }
}
