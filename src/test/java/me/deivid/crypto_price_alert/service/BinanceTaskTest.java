package me.deivid.crypto_price_alert.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import me.deivid.crypto_price_alert.enums.AlertType;
import me.deivid.crypto_price_alert.model.CryptoPrice;
import me.deivid.crypto_price_alert.model.UserAlert;
import me.deivid.crypto_price_alert.repository.CryptoPriceRepository;
import me.deivid.crypto_price_alert.repository.UserAlertRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.mail.MailSendException;
import me.deivid.crypto_price_alert.RelogioControlado;
import me.deivid.crypto_price_alert.client.BinancePriceClient;
import me.deivid.crypto_price_alert.client.BinancePriceStream;
import me.deivid.crypto_price_alert.client.LatestPriceStore;
import me.deivid.crypto_price_alert.coordination.LeaderLease;
import me.deivid.crypto_price_alert.dto.PriceQuote;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.http.HttpMethod.GET;

/**
 * Testes de CARACTERIZAÇÃO do ciclo do BinanceTask.
 *
 * Eles registram o comportamento atual (inclusive os defeitos conhecidos, marcados com
 * "COMPORTAMENTO ATUAL") para servir de rede de segurança na refatoração SOLID.
 * Se um teste quebrar durante a refatoração, mudamos comportamento sem querer.
 * Quando um defeito for corrigido de propósito, o teste correspondente muda junto.
 *
 * Defeitos já corrigidos:
 * - Etapa 3 (concorrência): erro da Binance em um símbolo não derruba mais o ciclo.
 *
 * Etapa 4 (WebSocket): o preço passa a vir do WebSocket quando há um recente. Os testes das
 * etapas anteriores continuam valendo para o caminho REST (o store começa vazio, então tudo
 * cai no REST); o grupo "origem do preço" cobre o caminho do WebSocket.
 */
@ExtendWith(MockitoExtension.class)
class BinanceTaskTest {

    private static final String URL_BINANCE = "https://api.binance.com/api/v3/ticker/price?symbol=";
    private static final String REMETENTE = "sistema@crypto.test";

    @Mock private CryptoPriceRepository cryptoPriceRepository;
    @Mock private UserAlertRepository userAlertRepository;
    @Mock private EmailService emailService;
    @Mock private PriceCacheService priceCacheService;
    @Mock private BinancePriceStream priceStream;   // a conexão real é testada no BinancePriceStreamTest

    private static final Duration IDADE_MAXIMA = Duration.ofSeconds(5);
    private static final Duration INTERVALO_HISTORICO = Duration.ofSeconds(10);

    private SimpleMeterRegistry meterRegistry;
    private LiderancaFalsa lideranca;
    private RelogioControlado relogio;
    private LatestPriceStore latestPrices;
    private BinanceTask task;
    private MockRestServiceServer binance;

    @BeforeEach
    void setUp() {
        // Montamos o ciclo com as classes REAIS da refatoração e mockamos só as bordas
        // (banco, e-mail, cache, HTTP). Assim estes testes continuam verificando o
        // comportamento do ciclo inteiro, não a estrutura interna.
        meterRegistry = new SimpleMeterRegistry();
        lideranca = new LiderancaFalsa();   // por padrão esta instância é a líder
        relogio = new RelogioControlado();
        latestPrices = new LatestPriceStore(relogio);
        RestTemplate restTemplate = new RestTemplate();
        // As consultas agora rodam em paralelo: a ordem em que as requisições chegam
        // ao servidor falso não é garantida, então não exigimos ordem.
        binance = MockRestServiceServer.bindTo(restTemplate).ignoreExpectOrder(true).build();

        task = montarTask(new BinancePriceClient(restTemplate, meterRegistry));
    }

    private BinanceTask montarTask(BinancePriceClient restClient) {
        return new BinanceTask(
                userAlertRepository,
                new PriceFeedService(priceStream, latestPrices, restClient, meterRegistry, relogio, IDADE_MAXIMA),
                new AlertTriggerService(
                        new PriceAlertService(),   // regra pura: usamos a implementação real
                        new AlertNotificationService(emailService, REMETENTE),
                        userAlertRepository),
                new PriceHistoryService(cryptoPriceRepository, priceCacheService, INTERVALO_HISTORICO, relogio),
                lideranca,
                meterRegistry
        );
    }

    /** Liderança controlada pelo teste: responde "sim" até mandarmos responder outra coisa. */
    static class LiderancaFalsa implements LeaderLease {
        boolean lider = true;
        final Deque<Boolean> proximasRespostas = new ArrayDeque<>();   // têm prioridade sobre "lider"

        @Override
        public boolean tentarLiderar() {
            return proximasRespostas.isEmpty() ? lider : proximasRespostas.poll();
        }

        @Override
        public void liberar() {
            lider = false;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static UserAlert alerta(long id, String symbol, String limite, AlertType tipo, String email) {
        UserAlert alert = new UserAlert();
        alert.setId(id);
        alert.setSymbol(symbol);
        alert.setPriceLimit(new BigDecimal(limite));
        alert.setAlertType(tipo);
        alert.setEmail(email);
        return alert;
    }

    private void binanceResponde(String symbol, String preco) {
        binance.expect(once(), requestTo(URL_BINANCE + symbol))
                .andExpect(method(GET))
                .andRespond(withSuccess(
                        "{\"symbol\":\"" + symbol + "\",\"price\":\"" + preco + "\"}",
                        MediaType.APPLICATION_JSON));
    }

    // Preço chegando pelo WebSocket, gerado na Binance "agora" (no relógio do teste).
    private void webSocketEntrega(String symbol, String preco) {
        latestPrices.atualizar(new PriceQuote(symbol, new BigDecimal(preco)), relogio.instant());
    }

    private List<CryptoPrice> historicoGravado(int vezes) {
        ArgumentCaptor<CryptoPrice> captor = ArgumentCaptor.forClass(CryptoPrice.class);
        verify(cryptoPriceRepository, times(vezes)).save(captor.capture());
        return captor.getAllValues();
    }

    // ------------------------------------------------------------------ casos

    @Test
    @DisplayName("sem alertas ativos: não consulta a Binance e não grava nada")
    void semAlertasAtivos() {
        when(userAlertRepository.findByActiveTrue()).thenReturn(List.of());

        task.executeTask();

        binance.verify();   // nenhuma requisição esperada, nenhuma feita
        verifyNoInteractions(cryptoPriceRepository, emailService, priceCacheService);
        verify(priceStream).acompanhar(List.of());   // nada para acompanhar: cancela as assinaturas
    }

    @Nested
    @DisplayName("quando o alerta dispara")
    class QuandoDispara {

        @Test
        @DisplayName("UP com preço acima do limite: envia e-mail, desativa o alerta, grava histórico e cache")
        void upAcimaDoLimite() {
            UserAlert alert = alerta(1, "BTCUSDT", "90000.00", AlertType.UP, "user@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(alert));
            binanceResponde("BTCUSDT", "95000.00000000");

            task.executeTask();

            binance.verify();
            // COMPORTAMENTO ATUAL: o texto diz "preço definido de" mas mostra o preço ATUAL, não o limite
            verify(emailService).disparaEmail(REMETENTE, "user@test.com",
                    "Seu alerta para a moeda BTCUSDT bateu o preço definido de 95000.00000000");
            assertThat(alert.isActive()).isFalse();
            verify(userAlertRepository).save(alert);

            CryptoPrice historico = historicoGravado(1).get(0);
            assertThat(historico.getSymbol()).isEqualTo("BTCUSDT");
            assertThat(historico.getPrice()).isEqualByComparingTo("95000");
            verify(priceCacheService).savePrice(any(), any());
        }

        @Test
        @DisplayName("DOWN com preço abaixo do limite: dispara")
        void downAbaixoDoLimite() {
            UserAlert alert = alerta(1, "ETHUSDT", "3000.00", AlertType.DOWN, "user@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(alert));
            binanceResponde("ETHUSDT", "2500.00000000");

            task.executeTask();

            verify(emailService).disparaEmail(anyString(), anyString(), anyString());
            assertThat(alert.isActive()).isFalse();
        }

        @Test
        @DisplayName("preço exatamente igual ao limite: dispara tanto UP quanto DOWN")
        void precoIgualAoLimite() {
            UserAlert up = alerta(1, "BTCUSDT", "95000.00", AlertType.UP, "up@test.com");
            UserAlert down = alerta(2, "BTCUSDT", "95000.00", AlertType.DOWN, "down@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(up, down));
            binanceResponde("BTCUSDT", "95000.00000000");

            task.executeTask();

            verify(emailService).disparaEmail(anyString(), eq("up@test.com"), anyString());
            verify(emailService).disparaEmail(anyString(), eq("down@test.com"), anyString());
            assertThat(up.isActive()).isFalse();
            assertThat(down.isActive()).isFalse();
        }
    }

    @Nested
    @DisplayName("quando o alerta não dispara")
    class QuandoNaoDispara {

        @Test
        @DisplayName("UP com preço abaixo do limite: não envia e-mail, mas grava histórico e cache")
        void upAbaixoDoLimite() {
            UserAlert alert = alerta(1, "BTCUSDT", "100000.00", AlertType.UP, "user@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(alert));
            binanceResponde("BTCUSDT", "95000.00000000");

            task.executeTask();

            verifyNoInteractions(emailService);
            assertThat(alert.isActive()).isTrue();
            verify(userAlertRepository, never()).save(any());
            historicoGravado(1);
            verify(priceCacheService).savePrice(eq("BTCUSDT"), any());
        }

        @Test
        @DisplayName("DOWN com preço acima do limite: não dispara")
        void downAcimaDoLimite() {
            UserAlert alert = alerta(1, "ETHUSDT", "2000.00", AlertType.DOWN, "user@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(alert));
            binanceResponde("ETHUSDT", "2500.00000000");

            task.executeTask();

            verifyNoInteractions(emailService);
            assertThat(alert.isActive()).isTrue();
        }
    }

    @Nested
    @DisplayName("vários alertas e símbolos")
    class VariosAlertas {

        @Test
        @DisplayName("vários alertas do mesmo símbolo: UMA requisição, cada alerta avaliado separadamente")
        void mesmoSimbolo() {
            UserAlert dispara = alerta(1, "BTCUSDT", "90000.00", AlertType.UP, "a@test.com");
            UserAlert naoDispara = alerta(2, "BTCUSDT", "99000.00", AlertType.UP, "b@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(dispara, naoDispara));
            binanceResponde("BTCUSDT", "95000.00000000");

            task.executeTask();

            binance.verify();   // once(): uma requisição só, mesmo com dois alertas
            verify(emailService, times(1)).disparaEmail(anyString(), anyString(), anyString());
            assertThat(dispara.isActive()).isFalse();
            assertThat(naoDispara.isActive()).isTrue();
            historicoGravado(1);
        }

        @Test
        @DisplayName("símbolos diferentes: uma requisição e um registro de histórico por símbolo, na ordem dos alertas")
        void simbolosDiferentes() {
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(
                    alerta(1, "BTCUSDT", "999999.00", AlertType.UP, "a@test.com"),
                    alerta(2, "ETHUSDT", "999999.00", AlertType.UP, "b@test.com")));
            binanceResponde("BTCUSDT", "95000.00000000");
            binanceResponde("ETHUSDT", "2500.00000000");

            task.executeTask();

            binance.verify();
            assertThat(historicoGravado(2))
                    .extracting(CryptoPrice::getSymbol)
                    .containsExactly("BTCUSDT", "ETHUSDT");
            verify(priceCacheService, times(2)).savePrice(anyString(), any());
        }
    }

    @Nested
    @DisplayName("falhas")
    class Falhas {

        @Test
        @DisplayName("erro da Binance em um símbolo: ele é ignorado neste ciclo e os outros seguem normalmente")
        void erroNaBinanceIsolado() {
            UserAlert invalido = alerta(1, "XXXUSDT", "1.00", AlertType.UP, "a@test.com");
            UserAlert valido = alerta(2, "BTCUSDT", "90000.00", AlertType.UP, "b@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(invalido, valido));
            binance.expect(once(), requestTo(URL_BINANCE + "XXXUSDT")).andRespond(withBadRequest());
            binanceResponde("BTCUSDT", "95000.00000000");

            task.executeTask();   // não lança mais exceção

            binance.verify();
            // o símbolo válido foi processado por completo: disparou, desativou e gravou
            verify(emailService).disparaEmail(anyString(), eq("b@test.com"), anyString());
            assertThat(valido.isActive()).isFalse();
            assertThat(historicoGravado(1)).extracting(CryptoPrice::getSymbol).containsExactly("BTCUSDT");
            // o inválido não foi tocado
            assertThat(invalido.isActive()).isTrue();
            assertThat(meterRegistry.get("crypto.binance.fetch.errors").tag("symbol", "XXXUSDT").counter().count())
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("COMPORTAMENTO ATUAL: falha no envio de e-mail interrompe o ciclo, o alerta continua ativo e nada é gravado")
        void falhaNoEmail() {
            UserAlert alert = alerta(1, "BTCUSDT", "90000.00", AlertType.UP, "user@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(alert));
            binanceResponde("BTCUSDT", "95000.00000000");
            doThrow(new MailSendException("SMTP fora do ar"))
                    .when(emailService).disparaEmail(anyString(), anyString(), anyString());

            assertThatThrownBy(() -> task.executeTask()).isInstanceOf(MailSendException.class);

            assertThat(alert.isActive()).isTrue();   // vai tentar (e mandar e-mail) de novo no próximo ciclo
            verify(userAlertRepository, never()).save(any());
            verifyNoInteractions(cryptoPriceRepository, priceCacheService);
        }
    }

    @Nested
    @DisplayName("métricas")
    class Metricas {

        @Test
        @DisplayName("registra um ciclo e uma requisição por símbolo")
        void registraTimers() {
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(
                    alerta(1, "BTCUSDT", "999999.00", AlertType.UP, "a@test.com")));
            binanceResponde("BTCUSDT", "95000.00000000");

            task.executeTask();

            assertThat(meterRegistry.get("crypto.cycle.duration").timer().count()).isEqualTo(1);
            assertThat(meterRegistry.get("crypto.binance.fetch").tag("symbol", "BTCUSDT").timer().count())
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("o ciclo é registrado mesmo quando termina com exceção")
        void registraCicloComErro() {
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(
                    alerta(1, "BTCUSDT", "90000.00", AlertType.UP, "a@test.com")));
            binanceResponde("BTCUSDT", "95000.00000000");
            doThrow(new MailSendException("SMTP fora do ar"))
                    .when(emailService).disparaEmail(anyString(), anyString(), anyString());

            assertThatThrownBy(() -> task.executeTask()).isInstanceOf(MailSendException.class);

            assertThat(meterRegistry.get("crypto.cycle.duration").timer().count()).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("concorrência")
    class Concorrencia {

        @Test
        @DisplayName("as consultas à Binance rodam ao mesmo tempo, não uma depois da outra")
        void consultasEmParalelo() {
            // Cada consulta falsa só termina quando AS DUAS já começaram.
            // Se o código consultasse em sequência, a primeira ficaria esperando a segunda,
            // que nunca começaria: estouraria o tempo e o símbolo seria ignorado.
            CountDownLatch ambasComecaram = new CountDownLatch(2);
            BinancePriceClient clienteFalso = new BinancePriceClient(new RestTemplate(), meterRegistry) {
                @Override
                public PriceQuote buscarCotacao(String symbol) {
                    ambasComecaram.countDown();
                    try {
                        if (!ambasComecaram.await(2, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("consultas não rodaram em paralelo");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return new PriceQuote(symbol, new BigDecimal("100"));
                }
            };
            BinanceTask taskComClienteFalso = montarTask(clienteFalso);
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(
                    alerta(1, "BTCUSDT", "999999.00", AlertType.UP, "a@test.com"),
                    alerta(2, "ETHUSDT", "999999.00", AlertType.UP, "b@test.com")));

            taskComClienteFalso.executeTask();

            // os dois símbolos foram processados, e na ordem original dos alertas
            assertThat(historicoGravado(2))
                    .extracting(CryptoPrice::getSymbol)
                    .containsExactly("BTCUSDT", "ETHUSDT");
        }
    }

    @Nested
    @DisplayName("origem do preço (WebSocket com REST de reserva)")
    class OrigemDoPreco {

        @Test
        @DisplayName("o ciclo pede ao WebSocket para acompanhar os símbolos dos alertas ativos")
        void acompanhaSimbolosAtivos() {
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(
                    alerta(1, "BTCUSDT", "999999.00", AlertType.UP, "a@test.com"),
                    alerta(2, "BTCUSDT", "999999.00", AlertType.UP, "b@test.com"),
                    alerta(3, "ETHUSDT", "999999.00", AlertType.UP, "c@test.com")));
            binanceResponde("BTCUSDT", "95000.00000000");
            binanceResponde("ETHUSDT", "2500.00000000");

            task.executeTask();

            verify(priceStream).acompanhar(List.of("BTCUSDT", "ETHUSDT"));
        }

        @Test
        @DisplayName("preço recente do WebSocket: usa ele, sem nenhuma requisição REST, e o alerta dispara")
        void usaPrecoDoWebSocket() {
            UserAlert alert = alerta(1, "BTCUSDT", "90000.00", AlertType.UP, "user@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(alert));
            webSocketEntrega("BTCUSDT", "95000.00000000");
            relogio.avancar(Duration.ofMillis(400));

            task.executeTask();

            binance.verify();   // nenhuma requisição esperada, nenhuma feita
            verify(emailService).disparaEmail(anyString(), eq("user@test.com"), anyString());
            assertThat(alert.isActive()).isFalse();
            assertThat(historicoGravado(1).get(0).getPrice()).isEqualByComparingTo("95000");
            assertThat(meterRegistry.get("crypto.price.source").tag("source", "websocket").counter().count())
                    .isEqualTo(1);
            // atraso = do evento na Binance até o ciclo usar o preço
            assertThat(meterRegistry.get("crypto.price.lag").timer().totalTime(TimeUnit.MILLISECONDS))
                    .isEqualTo(400);
        }

        @Test
        @DisplayName("o atraso é medido só quando o preço é novo, não a cada ciclo que reusa o mesmo preço")
        void atrasoSoDePrecoNovo() {
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(
                    alerta(1, "BTCUSDT", "999999.00", AlertType.UP, "a@test.com")));
            webSocketEntrega("BTCUSDT", "95000");

            task.executeTask();
            relogio.avancar(Duration.ofSeconds(1));
            task.executeTask();   // mesmo preço (a Binance não mandou nada novo: não mudou)
            webSocketEntrega("BTCUSDT", "95001");
            task.executeTask();

            assertThat(meterRegistry.get("crypto.price.source").tag("source", "websocket").counter().count())
                    .isEqualTo(3);
            assertThat(meterRegistry.get("crypto.price.lag").timer().count()).isEqualTo(2);
        }

        @Test
        @DisplayName("preço do WebSocket mais velho que a trava de segurança: ignora e consulta via REST")
        void precoVelhoCaiNoRest() {
            UserAlert alert = alerta(1, "BTCUSDT", "90000.00", AlertType.UP, "user@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(alert));
            webSocketEntrega("BTCUSDT", "80000.00000000");
            relogio.avancar(IDADE_MAXIMA.plusMillis(1));
            binanceResponde("BTCUSDT", "95000.00000000");

            task.executeTask();

            binance.verify();
            // disparou com o preço do REST (95000), não com o velho do WebSocket (80000)
            verify(emailService).disparaEmail(REMETENTE, "user@test.com",
                    "Seu alerta para a moeda BTCUSDT bateu o preço definido de 95000.00000000");
            assertThat(meterRegistry.get("crypto.price.source").tag("source", "rest").counter().count())
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("um símbolo com preço no WebSocket e outro sem: só o sem preço vai ao REST")
        void misturaWebSocketERest() {
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(
                    alerta(1, "BTCUSDT", "999999.00", AlertType.UP, "a@test.com"),
                    alerta(2, "ETHUSDT", "999999.00", AlertType.UP, "b@test.com")));
            webSocketEntrega("BTCUSDT", "95000.00000000");
            binanceResponde("ETHUSDT", "2500.00000000");   // só ETH é esperado no REST

            task.executeTask();

            binance.verify();
            assertThat(historicoGravado(2))
                    .extracting(CryptoPrice::getSymbol)
                    .containsExactly("BTCUSDT", "ETHUSDT");
        }
    }

    @Nested
    @DisplayName("histórico com ciclo de 1s")
    class Historico {

        @Test
        @DisplayName("grava no Postgres no máximo uma vez a cada 10s por símbolo; o Redis é atualizado todo ciclo")
        void historicoEspacado() {
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(
                    alerta(1, "BTCUSDT", "999999.00", AlertType.UP, "a@test.com")));

            for (int segundo = 0; segundo <= 10; segundo++) {   // 11 ciclos: t = 0s, 1s, ..., 10s
                webSocketEntrega("BTCUSDT", "95000");
                task.executeTask();
                relogio.avancar(Duration.ofSeconds(1));
            }

            historicoGravado(2);   // t = 0s e t = 10s
            verify(priceCacheService, times(11)).savePrice(eq("BTCUSDT"), any());
        }
    }

    @Nested
    @DisplayName("várias instâncias (liderança)")
    class Lideranca {

        @Test
        @DisplayName("instância que não é líder: pula o ciclo inteiro (nem lê os alertas)")
        void naoLiderPulaCiclo() {
            lideranca.lider = false;

            task.executeTask();

            verifyNoInteractions(userAlertRepository, emailService, cryptoPriceRepository, priceCacheService, priceStream);
            assertThat(meterRegistry.get("crypto.cycle.duration").timer().count()).isZero();
        }

        @Test
        @DisplayName("deixou de ser líder: fecha o WebSocket (só a líder coleta preços)")
        void perdeuLiderancaPausaColeta() {
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of());
            task.executeTask();   // líder
            lideranca.lider = false;

            task.executeTask();   // não é mais

            verify(priceStream).pausar();
        }

        @Test
        @DisplayName("nunca foi líder: não precisa fechar nada")
        void nuncaFoiLiderNaoPausa() {
            lideranca.lider = false;

            task.executeTask();
            task.executeTask();

            verify(priceStream, never()).pausar();
        }

        @Test
        @DisplayName("perdeu a liderança no meio do ciclo: para antes do próximo símbolo, sem mandar e-mail por ele")
        void perdeuNoMeioDoCiclo() {
            UserAlert btc = alerta(1, "BTCUSDT", "90000.00", AlertType.UP, "a@test.com");
            UserAlert eth = alerta(2, "ETHUSDT", "2000.00", AlertType.UP, "b@test.com");
            when(userAlertRepository.findByActiveTrue()).thenReturn(List.of(btc, eth));
            webSocketEntrega("BTCUSDT", "95000");
            webSocketEntrega("ETHUSDT", "2500");
            // início do ciclo: líder; antes do BTC: líder; antes do ETH: outra instância assumiu
            lideranca.proximasRespostas.addAll(List.of(true, true, false));

            task.executeTask();

            verify(emailService).disparaEmail(anyString(), eq("a@test.com"), anyString());
            verify(emailService, never()).disparaEmail(anyString(), eq("b@test.com"), anyString());
            assertThat(eth.isActive()).isTrue();   // a nova líder vai processar
        }
    }
}
