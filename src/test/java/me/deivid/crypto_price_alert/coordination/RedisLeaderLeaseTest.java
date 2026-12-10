package me.deivid.crypto_price_alert.coordination;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Testa o lease contra o Redis REAL (o do docker compose, localhost:6379): o que importa aqui é o
 * comportamento do Redis (expiração, atomicidade do script), que um mock não reproduziria.
 * Cada teste usa uma chave própria, então não interfere na aplicação rodando.
 * Se o Redis não estiver no ar, os testes deste grupo são pulados (não falham).
 */
class RedisLeaderLeaseTest {

    private static final Duration PRAZO = Duration.ofSeconds(10);

    private LettuceConnectionFactory conexao;
    private StringRedisTemplate redis;
    private String chave;

    @BeforeEach
    void setUp() {
        conexao = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 6379));
        conexao.afterPropertiesSet();
        conexao.start();
        redis = new StringRedisTemplate(conexao);
        chave = "teste:leader:" + UUID.randomUUID();
        boolean redisNoAr;
        try {
            redisNoAr = "PONG".equals(redis.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> c.ping()));
        } catch (RuntimeException e) {
            redisNoAr = false;
        }
        assumeTrue(redisNoAr, "Redis não está no ar em localhost:6379 (docker compose up -d)");
    }

    @AfterEach
    void tearDown() {
        try {
            redis.delete(chave);
        } catch (RuntimeException ignored) {
            // Redis fora do ar: nada para limpar
        }
        conexao.destroy();
    }

    private RedisLeaderLease instancia(String id, Duration prazo) {
        return new RedisLeaderLease(redis, new SimpleMeterRegistry(), chave, prazo, id);
    }

    @Nested
    @DisplayName("com o Redis no ar")
    class ComRedis {

        @Test
        @DisplayName("a primeira instância vira líder; a segunda não")
        void soUmaLider() {
            RedisLeaderLease a = instancia("A", PRAZO);
            RedisLeaderLease b = instancia("B", PRAZO);

            assertThat(a.tentarLiderar()).isTrue();
            assertThat(b.tentarLiderar()).isFalse();
            assertThat(redis.opsForValue().get(chave)).isEqualTo("A");
        }

        @Test
        @DisplayName("a líder continua líder a cada tentativa, e cada tentativa renova o prazo")
        void liderRenova() {
            RedisLeaderLease a = instancia("A", PRAZO);
            a.tentarLiderar();
            redis.expire(chave, Duration.ofSeconds(2));   // simula o prazo quase no fim

            assertThat(a.tentarLiderar()).isTrue();

            assertThat(redis.getExpire(chave)).isGreaterThan(5);   // voltou para ~10s
        }

        @Test
        @DisplayName("a líder para de renovar (morreu): o lease expira e outra instância assume")
        void outraAssumeQuandoExpira() throws InterruptedException {
            RedisLeaderLease a = instancia("A", Duration.ofMillis(300));
            RedisLeaderLease b = instancia("B", Duration.ofMillis(300));
            a.tentarLiderar();
            assertThat(b.tentarLiderar()).isFalse();

            Thread.sleep(500);   // A "morreu": não renovou dentro do prazo

            assertThat(b.tentarLiderar()).isTrue();
            assertThat(a.tentarLiderar()).isFalse();   // A volta, mas agora a líder é B
        }

        @Test
        @DisplayName("liberar: a líder sai e outra assume na hora, sem esperar o prazo")
        void liberarPassaAVez() {
            RedisLeaderLease a = instancia("A", PRAZO);
            RedisLeaderLease b = instancia("B", PRAZO);
            a.tentarLiderar();

            a.liberar();

            assertThat(b.tentarLiderar()).isTrue();
        }

        @Test
        @DisplayName("aplicação desligando: libera o lease e não pega de volta nos ciclos que ainda rodarem")
        void desligandoNaoRetomaLideranca() {
            RedisLeaderLease a = instancia("A", PRAZO);
            RedisLeaderLease b = instancia("B", PRAZO);
            a.tentarLiderar();

            a.aoEncerrarAplicacao();

            assertThat(a.tentarLiderar()).isFalse();   // um último ciclo do agendador antes de ele parar
            assertThat(b.tentarLiderar()).isTrue();
        }

        @Test
        @DisplayName("liberar nunca apaga o lease de OUTRA instância")
        void naoApagaLeaseDeOutra() {
            RedisLeaderLease a = instancia("A", Duration.ofMillis(300));
            RedisLeaderLease b = instancia("B", PRAZO);
            a.tentarLiderar();
            redis.delete(chave);          // o lease de A "expirou"...
            b.tentarLiderar();            // ...e B assumiu, mas A ainda acha que é líder

            a.liberar();                  // A desligando: não pode derrubar B

            assertThat(redis.opsForValue().get(chave)).isEqualTo("B");
        }
    }

    @Test
    @DisplayName("Redis fora do ar: a instância NÃO se considera líder (prefere atrasar a duplicar e-mail)")
    @SuppressWarnings("unchecked")
    void semRedisNaoLidera() {
        StringRedisTemplate redisFora = mock(StringRedisTemplate.class);
        when(redisFora.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("Connection refused"));
        RedisLeaderLease lease = new RedisLeaderLease(redisFora, new SimpleMeterRegistry(), chave, PRAZO, "A");

        assertThat(lease.tentarLiderar()).isFalse();
    }
}
