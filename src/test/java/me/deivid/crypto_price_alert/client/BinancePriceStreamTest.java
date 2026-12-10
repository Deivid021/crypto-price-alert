package me.deivid.crypto_price_alert.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import me.deivid.crypto_price_alert.RelogioControlado;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Testa o BinancePriceStream sem rede: o "conector" devolve um WebSocket falso que só anota
 * o que foi enviado, e o teste faz o papel da Binance chamando o Listener diretamente.
 */
class BinancePriceStreamTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private SimpleMeterRegistry meterRegistry;
    private LatestPriceStore store;
    private ScheduledExecutorService agendador;
    private BinancePriceStream stream;

    // cada tentativa de conexão entra nesta fila; o teste decide se ela dá certo ou falha
    private final LinkedBlockingQueue<Tentativa> tentativas = new LinkedBlockingQueue<>();
    private boolean conexoesFalham;

    private record Tentativa(WebSocket.Listener listener, WebSocketFalso ws) {}

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        store = new LatestPriceStore(new RelogioControlado());
        agendador = Executors.newSingleThreadScheduledExecutor();
        stream = criarStream(Duration.ofMinutes(1));
    }

    private BinancePriceStream criarStream(Duration limiteSemAtividade) {
        BinancePriceStream.Conector conectorFalso = listener -> {
            WebSocketFalso ws = new WebSocketFalso();
            tentativas.add(new Tentativa(listener, ws));
            return conexoesFalham
                    ? CompletableFuture.failedFuture(new java.io.IOException("Binance fora do ar"))
                    : CompletableFuture.completedFuture(ws);
        };
        return new BinancePriceStream(store, objectMapper, meterRegistry, conectorFalso, agendador,
                Duration.ofMillis(10), limiteSemAtividade);
    }

    @AfterEach
    void tearDown() {
        agendador.shutdownNow();
    }

    // ---------------------------------------------------------------- helpers

    private Tentativa proximaTentativa() throws InterruptedException {
        Tentativa tentativa = tentativas.poll(2, TimeUnit.SECONDS);
        assertThat(tentativa).as("esperava uma tentativa de conexão").isNotNull();
        return tentativa;
    }

    // Na reconexão quem conecta é a thread do agendador, não a do teste: espera o SUBSCRIBE sair.
    private String primeiroEnvio(WebSocketFalso ws) throws InterruptedException {
        long limite = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (ws.enviados.isEmpty() && System.nanoTime() < limite) {
            Thread.sleep(5);
        }
        assertThat(ws.enviados).as("esperava o SUBSCRIBE na nova conexão").isNotEmpty();
        return ws.enviados.get(0);
    }

    private JsonNode pedido(String json) throws Exception {
        return objectMapper.readTree(json);
    }

    private List<String> params(String json) throws Exception {
        List<String> params = new ArrayList<>();
        pedido(json).get("params").forEach(p -> params.add(p.asText()));
        return params;
    }

    private static String miniTicker(String symbol, String preco) {
        return "{\"e\":\"24hrMiniTicker\",\"E\":1767268800000,\"s\":\"" + symbol + "\",\"c\":\"" + preco
                + "\",\"o\":\"1\",\"h\":\"1\",\"l\":\"1\",\"v\":\"1\",\"q\":\"1\"}";
    }

    // ------------------------------------------------------------------ casos

    @Nested
    @DisplayName("conexão e assinaturas")
    class Assinaturas {

        @Test
        @DisplayName("sem símbolos: não conecta")
        void semSimbolosNaoConecta() {
            stream.acompanhar(List.of());

            assertThat(tentativas).isEmpty();
        }

        @Test
        @DisplayName("primeiros símbolos: conecta e assina todos em UMA mensagem")
        void conectaEAssina() throws Exception {
            stream.acompanhar(List.of("BTCUSDT", "ETHUSDT"));

            WebSocketFalso ws = proximaTentativa().ws();
            assertThat(ws.enviados).hasSize(1);
            assertThat(pedido(ws.enviados.get(0)).get("method").asText()).isEqualTo("SUBSCRIBE");
            assertThat(params(ws.enviados.get(0))).containsExactly("btcusdt@miniTicker", "ethusdt@miniTicker");
            assertThat(meterRegistry.get("crypto.binance.ws.connected").gauge().value()).isEqualTo(1);
        }

        @Test
        @DisplayName("mesmos símbolos no ciclo seguinte: não manda nada de novo")
        void mesmosSimbolosNaoReenvia() throws Exception {
            stream.acompanhar(List.of("BTCUSDT"));
            WebSocketFalso ws = proximaTentativa().ws();

            stream.acompanhar(List.of("BTCUSDT"));

            assertThat(ws.enviados).hasSize(1);
            assertThat(tentativas).isEmpty();   // e não abre outra conexão
        }

        @Test
        @DisplayName("símbolos mudaram: cancela só os removidos e assina só os novos")
        void assinaSoADiferenca() throws Exception {
            stream.acompanhar(List.of("BTCUSDT", "ETHUSDT"));
            Tentativa conexao = proximaTentativa();
            WebSocketFalso ws = conexao.ws();
            conexao.listener().onText(ws, miniTicker("ETHUSDT", "2500"), true);

            stream.acompanhar(List.of("BTCUSDT", "SOLUSDT"));

            assertThat(ws.enviados).hasSize(3);
            assertThat(pedido(ws.enviados.get(1)).get("method").asText()).isEqualTo("UNSUBSCRIBE");
            assertThat(store.recente("ETHUSDT", Duration.ofMinutes(5))).isEmpty();   // sem assinatura, sem preço
            assertThat(params(ws.enviados.get(1))).containsExactly("ethusdt@miniTicker");
            assertThat(pedido(ws.enviados.get(2)).get("method").asText()).isEqualTo("SUBSCRIBE");
            assertThat(params(ws.enviados.get(2))).containsExactly("solusdt@miniTicker");
        }
    }

    @Nested
    @DisplayName("mensagens recebidas")
    class Mensagens {

        @Test
        @DisplayName("miniTicker: guarda o último preço no store")
        void miniTickerAtualizaStore() throws Exception {
            stream.acompanhar(List.of("BTCUSDT"));
            Tentativa conexao = proximaTentativa();

            conexao.listener().onText(conexao.ws(), miniTicker("BTCUSDT", "95000.12000000"), true);

            assertThat(store.recente("BTCUSDT", Duration.ofSeconds(5))).hasValueSatisfying(c -> {
                assertThat(c.quote().price()).isEqualByComparingTo("95000.12");
                assertThat(c.eventoEm()).isEqualTo(java.time.Instant.ofEpochMilli(1767268800000L));   // campo "E"
            });
            assertThat(meterRegistry.get("crypto.binance.ws.messages").counter().count()).isEqualTo(1);
        }

        @Test
        @DisplayName("mensagem que chega em pedaços: só é tratada quando o último pedaço chega")
        void mensagemFragmentada() throws Exception {
            stream.acompanhar(List.of("BTCUSDT"));
            Tentativa conexao = proximaTentativa();
            String completa = miniTicker("BTCUSDT", "95000");

            conexao.listener().onText(conexao.ws(), completa.substring(0, 20), false);
            assertThat(store.recente("BTCUSDT", Duration.ofSeconds(5))).isEmpty();

            conexao.listener().onText(conexao.ws(), completa.substring(20), true);
            assertThat(store.recente("BTCUSDT", Duration.ofSeconds(5))).isPresent();
        }

        @Test
        @DisplayName("resposta de assinatura e mensagem inválida: ignoradas, sem quebrar")
        void ignoraOutrasMensagens() throws Exception {
            stream.acompanhar(List.of("BTCUSDT"));
            Tentativa conexao = proximaTentativa();

            conexao.listener().onText(conexao.ws(), "{\"result\":null,\"id\":1}", true);
            conexao.listener().onText(conexao.ws(), "isso não é json", true);

            assertThat(meterRegistry.get("crypto.binance.ws.messages").counter().count()).isZero();
            assertThat(conexao.ws().pedidosDeMensagem).isEqualTo(2);   // continua pedindo as próximas
        }
    }

    @Nested
    @DisplayName("reconexão")
    class Reconexao {

        @Test
        @DisplayName("Binance fecha a conexão: reconecta sozinho e assina de novo os mesmos símbolos")
        void reconectaQuandoCai() throws Exception {
            stream.acompanhar(List.of("BTCUSDT", "ETHUSDT"));
            Tentativa primeira = proximaTentativa();

            primeira.listener().onText(primeira.ws(), miniTicker("BTCUSDT", "95000"), true);
            primeira.listener().onClose(primeira.ws(), 1001, "going away");
            assertThat(meterRegistry.get("crypto.binance.ws.connected").gauge().value()).isZero();
            // sem conexão não dá para saber se o preço mudou: o preço guardado é descartado
            assertThat(store.recente("BTCUSDT", Duration.ofMinutes(5))).isEmpty();

            Tentativa segunda = proximaTentativa();   // o agendador reconecta sem ninguém chamar acompanhar()
            assertThat(segunda.ws()).isNotSameAs(primeira.ws());
            assertThat(params(primeiroEnvio(segunda.ws()))).containsExactly("btcusdt@miniTicker", "ethusdt@miniTicker");
            assertThat(meterRegistry.get("crypto.binance.ws.reconnections").counter().count()).isEqualTo(1);
        }

        @Test
        @DisplayName("falha ao conectar: continua tentando até conseguir")
        void tentaDeNovoQuandoNaoConecta() throws Exception {
            conexoesFalham = true;
            stream.acompanhar(List.of("BTCUSDT"));
            proximaTentativa();   // 1ª: falha
            proximaTentativa();   // 2ª: falha
            conexoesFalham = false;

            WebSocketFalso ws = proximaTentativa().ws();   // 3ª: conecta

            assertThat(params(primeiroEnvio(ws))).containsExactly("btcusdt@miniTicker");
        }

        @Test
        @DisplayName("erro de uma conexão antiga (já substituída) não derruba a conexão atual")
        void avisoAtrasadoIgnorado() throws Exception {
            stream.acompanhar(List.of("BTCUSDT"));
            Tentativa primeira = proximaTentativa();
            primeira.listener().onClose(primeira.ws(), 1001, "going away");
            primeiroEnvio(proximaTentativa().ws());   // a nova conexão já está de pé

            primeira.listener().onError(primeira.ws(), new java.io.IOException("atrasado"));

            assertThat(tentativas.poll(200, TimeUnit.MILLISECONDS)).isNull();   // não reconectou de novo
            assertThat(meterRegistry.get("crypto.binance.ws.connected").gauge().value()).isEqualTo(1);
        }

        @Test
        @DisplayName("conexão zumbi (nada chega, nem ping): derruba e reconecta")
        void reconectaSemAtividade() throws Exception {
            agendador.shutdownNow();
            agendador = Executors.newSingleThreadScheduledExecutor();
            BinancePriceStream comLimiteCurto = criarStream(Duration.ofMillis(200));
            comLimiteCurto.acompanhar(List.of("BTCUSDT"));
            Tentativa primeira = proximaTentativa();

            Tentativa segunda = proximaTentativa();   // ninguém fechou nada: foi o vigia de atividade

            assertThat(primeira.ws().fechado).isTrue();   // abortou a conexão zumbi
            assertThat(params(primeiroEnvio(segunda.ws()))).containsExactly("btcusdt@miniTicker");
        }

        @Test
        @DisplayName("pings da Binance mantêm a conexão viva mesmo sem preço novo")
        void pingMantemConexao() throws Exception {
            agendador.shutdownNow();
            agendador = Executors.newSingleThreadScheduledExecutor();
            BinancePriceStream comLimiteCurto = criarStream(Duration.ofMillis(400));
            comLimiteCurto.acompanhar(List.of("BTCUSDT"));
            Tentativa conexao = proximaTentativa();

            for (int i = 0; i < 20; i++) {   // ~1s de pings a cada 50ms: bem mais que o limite de 400ms
                conexao.listener().onPing(conexao.ws(), ByteBuffer.allocate(0));
                Thread.sleep(50);
            }

            assertThat(tentativas).isEmpty();
            assertThat(conexao.ws().fechado).isFalse();
        }

        @Test
        @DisplayName("pausar (deixou de ser líder): fecha, descarta os preços e não reconecta sozinho")
        void pausarFechaSemReconectar() throws Exception {
            stream.acompanhar(List.of("BTCUSDT"));
            Tentativa conexao = proximaTentativa();
            conexao.listener().onText(conexao.ws(), miniTicker("BTCUSDT", "95000"), true);

            stream.pausar();
            conexao.listener().onClose(conexao.ws(), 1000, "");   // a Binance confirma o fechamento

            assertThat(conexao.ws().fechado).isTrue();
            assertThat(store.recente("BTCUSDT", Duration.ofMinutes(5))).isEmpty();
            assertThat(tentativas.poll(200, TimeUnit.MILLISECONDS)).isNull();
            assertThat(meterRegistry.get("crypto.binance.ws.connected").gauge().value()).isZero();
        }

        @Test
        @DisplayName("depois de pausar, voltar a acompanhar (virou líder de novo) conecta outra vez")
        void voltaDepoisDePausar() throws Exception {
            stream.acompanhar(List.of("BTCUSDT"));
            proximaTentativa();
            stream.pausar();

            stream.acompanhar(List.of("ETHUSDT"));

            assertThat(params(primeiroEnvio(proximaTentativa().ws()))).containsExactly("ethusdt@miniTicker");
        }

        @Test
        @DisplayName("encerrar: fecha a conexão e não reconecta mais")
        void encerrarNaoReconecta() throws Exception {
            stream.acompanhar(List.of("BTCUSDT"));
            Tentativa conexao = proximaTentativa();

            stream.encerrar();
            conexao.listener().onClose(conexao.ws(), 1000, "");

            assertThat(conexao.ws().fechado).isTrue();
            assertThat(tentativas.poll(200, TimeUnit.MILLISECONDS)).isNull();
        }
    }

    /** WebSocket falso: anota o que foi enviado e responde tudo como sucesso. */
    static class WebSocketFalso implements WebSocket {

        final List<String> enviados = new CopyOnWriteArrayList<>();
        volatile int pedidosDeMensagem;
        volatile boolean fechado;

        @Override
        public CompletableFuture<WebSocket> sendText(CharSequence data, boolean last) {
            enviados.add(data.toString());
            return CompletableFuture.completedFuture(this);
        }

        @Override
        public CompletableFuture<WebSocket> sendClose(int statusCode, String reason) {
            fechado = true;
            return CompletableFuture.completedFuture(this);
        }

        @Override
        public void request(long n) {
            pedidosDeMensagem += (int) n;
        }

        @Override public CompletableFuture<WebSocket> sendBinary(ByteBuffer data, boolean last) { return CompletableFuture.completedFuture(this); }
        @Override public CompletableFuture<WebSocket> sendPing(ByteBuffer message) { return CompletableFuture.completedFuture(this); }
        @Override public CompletableFuture<WebSocket> sendPong(ByteBuffer message) { return CompletableFuture.completedFuture(this); }
        @Override public String getSubprotocol() { return ""; }
        @Override public boolean isOutputClosed() { return fechado; }
        @Override public boolean isInputClosed() { return false; }
        @Override public void abort() { fechado = true; }
    }
}
