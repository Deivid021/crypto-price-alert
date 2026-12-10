package me.deivid.crypto_price_alert.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import me.deivid.crypto_price_alert.dto.PriceQuote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Responsabilidade única: manter UMA conexão WebSocket com a Binance recebendo o preço dos
 * símbolos que têm alerta ativo, e entregar cada preço recebido ao {@link LatestPriceStore}.
 * Motivo para mudar: o protocolo da Binance ou a política de conexão/reconexão.
 *
 * Usa o cliente WebSocket que já vem no Java 11+ (java.net.http), sem dependência nova.
 * O próprio cliente responde os pings da Binance com pong, então a conexão não cai por inatividade.
 *
 * Conexão "zumbi": o TCP pode continuar aberto sem chegar nada (rede caiu no meio do caminho).
 * A Binance manda um ping a cada ~20s, então qualquer conexão viva recebe ALGO nesse intervalo.
 * Se passar {@code limiteSemAtividade} (60s) sem mensagem nem ping, a conexão é derrubada e refeita.
 *
 * Concorrência: o estado (conexão, símbolos desejados e inscritos) é alterado pela thread do
 * ciclo (acompanhar), pelas threads do cliente HTTP (conexão aberta/caída) e pela thread de
 * reconexão. Todo acesso a esse estado é feito dentro de métodos synchronized.
 */
@Component
public class BinancePriceStream {

    private static final Logger logger = LoggerFactory.getLogger(BinancePriceStream.class);

    // miniTicker: um resumo por símbolo a cada ~1s; o campo "c" é o último preço negociado.
    private static final String SUFIXO_STREAM = "@miniTicker";
    private static final Duration ATRASO_MAXIMO = Duration.ofSeconds(60);
    private static final Duration TIMEOUT_ENVIO = Duration.ofSeconds(5);

    /** Abre a conexão. Existe para os testes trocarem a rede por um WebSocket falso. */
    @FunctionalInterface
    interface Conector {
        CompletableFuture<WebSocket> conectar(WebSocket.Listener listener);
    }

    private final LatestPriceStore store;
    private final ObjectMapper objectMapper;
    private final Conector conector;
    private final ScheduledExecutorService agendador;
    private final Duration atrasoInicial;
    private final Duration limiteSemAtividade;
    private final Counter mensagensRecebidas;
    private final Counter tentativasDeReconexao;

    // ---- estado protegido por "this"
    private final Set<String> desejados = new LinkedHashSet<>();   // símbolos com alerta ativo
    private final Set<String> inscritos = new LinkedHashSet<>();   // símbolos já assinados na conexão atual
    private volatile WebSocket webSocket;                          // null = desconectado (volatile só para o gauge)
    private boolean conectando;
    private int tentativas;
    private long proximoId = 1;
    private boolean encerrado;
    private volatile long ultimaAtividadeNanos;   // última mensagem ou ping recebido

    @Autowired
    public BinancePriceStream(
            LatestPriceStore store,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            @Value("${crypto.binance.websocket.url:wss://stream.binance.com:9443/ws}") String url
    ) {
        this(store, objectMapper, meterRegistry, conectorReal(url),
                Executors.newSingleThreadScheduledExecutor(
                        Thread.ofPlatform().name("binance-ws-agendador").daemon().factory()),
                Duration.ofSeconds(1), Duration.ofSeconds(60));
    }

    BinancePriceStream(
            LatestPriceStore store,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry,
            Conector conector,
            ScheduledExecutorService agendador,
            Duration atrasoInicial,
            Duration limiteSemAtividade
    ) {
        this.store = store;
        this.objectMapper = objectMapper;
        this.conector = conector;
        this.agendador = agendador;
        this.atrasoInicial = atrasoInicial;
        this.limiteSemAtividade = limiteSemAtividade;
        this.mensagensRecebidas = Counter.builder("crypto.binance.ws.messages")
                .description("Preços recebidos pelo WebSocket da Binance")
                .register(meterRegistry);
        this.tentativasDeReconexao = Counter.builder("crypto.binance.ws.reconnections")
                .description("Tentativas de reconexão ao WebSocket da Binance")
                .register(meterRegistry);
        Gauge.builder("crypto.binance.ws.connected", this, s -> s.webSocket != null ? 1 : 0)
                .description("1 se o WebSocket da Binance está conectado, 0 se não")
                .register(meterRegistry);

        long verificacaoMs = Math.max(limiteSemAtividade.toMillis() / 4, 1);
        agendador.scheduleWithFixedDelay(this::verificarAtividade, verificacaoMs, verificacaoMs, TimeUnit.MILLISECONDS);
    }

    private static Conector conectorReal(String url) {
        HttpClient httpClient = HttpClient.newHttpClient();
        return listener -> httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .buildAsync(URI.create(url), listener);
    }

    // ------------------------------------------------------------------ API

    /**
     * Informa quais símbolos devem ser acompanhados. Chamado a cada ciclo com os símbolos dos
     * alertas ativos: conecta na primeira vez e, depois, só assina/cancela o que mudou.
     */
    public synchronized void acompanhar(Collection<String> symbols) {
        if (encerrado) {
            return;
        }
        desejados.clear();
        desejados.addAll(symbols);

        if (webSocket != null) {
            sincronizarInscricoes();
        } else if (!conectando && !desejados.isEmpty()) {
            conectar();
        }
    }

    /**
     * Para de acompanhar tudo e fecha a conexão, mas pode voltar: o próximo acompanhar() com
     * símbolos conecta de novo. Usado quando a instância deixa de ser líder.
     */
    public synchronized void pausar() {
        desejados.clear();
        inscritos.clear();
        store.limpar();
        WebSocket atual = webSocket;
        webSocket = null;   // o onClose que vier depois é de uma conexão antiga: ignorado
        if (atual != null) {
            logger.info("Fechando o WebSocket da Binance: esta instância não precisa mais coletar preços");
            atual.sendClose(WebSocket.NORMAL_CLOSURE, "instância deixou de ser líder");
        }
    }

    @PreDestroy
    public synchronized void encerrar() {
        encerrado = true;
        agendador.shutdownNow();
        if (webSocket != null) {
            webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "aplicação encerrando");
            webSocket = null;
        }
    }

    // ------------------------------------------------------------- conexão

    private void conectar() {
        conectando = true;
        logger.info("Conectando ao WebSocket da Binance...");
        CompletableFuture<WebSocket> conexao;
        try {
            conexao = conector.conectar(new Ouvinte());
        } catch (RuntimeException e) {
            conexao = CompletableFuture.failedFuture(e);
        }
        conexao.whenComplete(this::aoConectar);
    }

    private synchronized void aoConectar(WebSocket ws, Throwable erro) {
        conectando = false;
        if (erro != null) {
            logger.warn("Falha ao conectar no WebSocket da Binance: {}", mensagem(erro));
            agendarReconexao();
            return;
        }
        if (encerrado || desejados.isEmpty()) {   // encerrou ou pausou enquanto conectava
            ws.sendClose(WebSocket.NORMAL_CLOSURE, encerrado ? "aplicação encerrando" : "nada para acompanhar");
            return;
        }
        if (ws.isInputClosed() || ws.isOutputClosed()) {   // caiu entre abrir e chegarmos aqui
            agendarReconexao();
            return;
        }
        logger.info("WebSocket da Binance conectado");
        ultimaAtividadeNanos = System.nanoTime();
        webSocket = ws;
        tentativas = 0;
        inscritos.clear();   // conexão nova não tem nenhuma assinatura
        sincronizarInscricoes();
    }

    private synchronized void perderConexao(WebSocket ws, String motivo) {
        if (ws != webSocket) {
            return;   // aviso atrasado de uma conexão antiga, já tratada
        }
        logger.warn("Conexão WebSocket com a Binance perdida: {}", motivo);
        webSocket = null;
        inscritos.clear();
        // Sem conexão não dá para saber se o preço mudou: descarta tudo e o REST assume até reconectar.
        store.limpar();
        agendarReconexao();
    }

    // Backoff exponencial: 1s, 2s, 4s, 8s... até 60s. Evita martelar a Binance enquanto ela está fora.
    private void agendarReconexao() {
        if (encerrado || desejados.isEmpty()) {
            return;   // nada para acompanhar: o próximo acompanhar() com símbolos reconecta
        }
        long atrasoMs = Math.min(atrasoInicial.toMillis() << Math.min(tentativas, 10), ATRASO_MAXIMO.toMillis());
        tentativas++;
        conectando = true;
        tentativasDeReconexao.increment();
        logger.info("Nova tentativa de conexão com a Binance em {} ms", atrasoMs);
        agendador.schedule(this::reconectar, atrasoMs, TimeUnit.MILLISECONDS);
    }

    private synchronized void verificarAtividade() {
        WebSocket atual = webSocket;
        if (atual == null) {
            return;
        }
        long semAtividadeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - ultimaAtividadeNanos);
        if (semAtividadeMs > limiteSemAtividade.toMillis()) {
            atual.abort();
            perderConexao(atual, "nenhuma mensagem nem ping há " + semAtividadeMs + " ms");
        }
    }

    private synchronized void reconectar() {
        conectando = false;
        if (!encerrado && webSocket == null && !desejados.isEmpty()) {
            conectar();
        }
    }

    // --------------------------------------------------------- assinaturas

    private void sincronizarInscricoes() {
        List<String> novos = desejados.stream().filter(s -> !inscritos.contains(s)).toList();
        List<String> removidos = inscritos.stream().filter(s -> !desejados.contains(s)).toList();
        try {
            // Uma mensagem por tipo, com todos os símbolos: a Binance limita a 5 mensagens/s por conexão.
            if (!removidos.isEmpty()) {
                enviar("UNSUBSCRIBE", removidos);
                removidos.forEach(inscritos::remove);
                store.remover(removidos);   // sem assinatura, o preço deixaria de ser atualizado
            }
            if (!novos.isEmpty()) {
                enviar("SUBSCRIBE", novos);
                inscritos.addAll(novos);
            }
        } catch (RuntimeException e) {
            WebSocket atual = webSocket;
            atual.abort();
            perderConexao(atual, "falha ao enviar assinatura: " + mensagem(e));
        }
    }

    private void enviar(String metodo, List<String> symbols) {
        Map<String, Object> pedido = new LinkedHashMap<>();
        pedido.put("method", metodo);
        pedido.put("params", symbols.stream().map(s -> s.toLowerCase(Locale.ROOT) + SUFIXO_STREAM).toList());
        pedido.put("id", proximoId++);
        String json;
        try {
            json = objectMapper.writeValueAsString(pedido);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        webSocket.sendText(json, true)
                .orTimeout(TIMEOUT_ENVIO.toMillis(), TimeUnit.MILLISECONDS)
                .join();
        logger.info("{} enviado à Binance: {}", metodo, symbols);
    }

    // ------------------------------------------------------------ mensagens

    void tratarMensagem(String json) {
        ultimaAtividadeNanos = System.nanoTime();
        try {
            JsonNode mensagem = objectMapper.readTree(json);
            if ("24hrMiniTicker".equals(mensagem.path("e").asText())) {
                store.atualizar(
                        new PriceQuote(mensagem.path("s").asText(), new BigDecimal(mensagem.path("c").asText())),
                        Instant.ofEpochMilli(mensagem.path("E").asLong()));
                mensagensRecebidas.increment();
            } else if (mensagem.has("error")) {
                logger.error("A Binance recusou um pedido no WebSocket: {}", mensagem.get("error"));
            }
            // Respostas de SUBSCRIBE/UNSUBSCRIBE ({"result":null,"id":N}) não precisam de tratamento.
        } catch (JsonProcessingException | RuntimeException e) {
            logger.warn("Mensagem inesperada do WebSocket da Binance: {}", json);
        }
    }

    private static String mensagem(Throwable erro) {
        Throwable causa = erro.getCause() != null ? erro.getCause() : erro;
        return causa.getClass().getSimpleName() + ": " + causa.getMessage();
    }

    /** Recebe os eventos de UMA conexão. Cada reconexão cria um Ouvinte novo. */
    private final class Ouvinte implements WebSocket.Listener {

        // Uma mensagem de texto pode chegar em pedaços; só tratamos quando o último chega (last = true).
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String completa = buffer.toString();
                buffer.setLength(0);
                tratarMensagem(completa);
            }
            ws.request(1);   // pede a próxima mensagem (o cliente só entrega quando pedimos)
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket ws, ByteBuffer message) {
            // O pong é enviado automaticamente pelo cliente; aqui só registramos que a conexão está viva.
            ultimaAtividadeNanos = System.nanoTime();
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            perderConexao(ws, "fechada pela Binance (" + statusCode + " " + reason + ")");
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            perderConexao(ws, mensagem(error));
        }
    }
}
