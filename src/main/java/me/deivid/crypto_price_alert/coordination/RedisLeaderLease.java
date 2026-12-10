package me.deivid.crypto_price_alert.coordination;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Lease de liderança no Redis: uma chave cujo VALOR é o id da instância líder e que EXPIRA sozinha.
 *
 * - Ninguém é líder (chave não existe): a primeira instância que gravar vira líder.
 * - A líder renova o prazo a cada ciclo (1s). As outras veem que a chave tem outro dono e esperam.
 * - Se a líder morrer, ela para de renovar: a chave expira (prazo padrão: 15s) e outra assume.
 * - Ao desligar normalmente, a líder apaga a chave e outra assume no ciclo seguinte.
 *   Isso acontece no ContextClosedEvent, o PRIMEIRO passo do desligamento do Spring: um @PreDestroy
 *   rodaria tarde demais, depois que a conexão com o Redis já foi fechada.
 *
 * Por que script Lua: "ler o dono e, se for eu, renovar" são dois comandos. Entre eles o lease
 * poderia expirar e outra instância assumir; eu renovaria o lease DELA. O Redis executa um script
 * Lua inteiro sem intercalar comandos de outros clientes, então ler + decidir + gravar é atômico.
 *
 * Se o Redis estiver fora do ar, esta instância se considera NÃO líder: sem coordenação não dá
 * para garantir que outra cópia não está processando também. Preferimos atrasar os alertas a
 * mandar e-mail duplicado.
 */
@Component
public class RedisLeaderLease implements LeaderLease {

    private static final Logger logger = LoggerFactory.getLogger(RedisLeaderLease.class);

    // KEYS[1] = chave do lease, ARGV[1] = id desta instância, ARGV[2] = prazo em ms
    private static final DefaultRedisScript<Long> TENTAR_LIDERAR = new DefaultRedisScript<>("""
            local dono = redis.call('GET', KEYS[1])
            if dono == ARGV[1] then
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
                return 1
            end
            if not dono then
                redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
                return 1
            end
            return 0
            """, Long.class);

    // Só apaga se o dono ainda for eu: nunca apaga o lease de outra instância.
    private static final DefaultRedisScript<Long> LIBERAR = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final String chave;
    private final Duration prazo;
    private final String idInstancia;
    private volatile boolean lider;
    private boolean encerrando;   // protegido por "this"

    @Autowired
    public RedisLeaderLease(
            StringRedisTemplate redis,
            MeterRegistry meterRegistry,
            @Value("${crypto.leader.key:crypto-price-alert:leader}") String chave,
            @Value("${crypto.leader.lease:15s}") Duration prazo
    ) {
        this(redis, meterRegistry, chave, prazo, gerarIdInstancia());
    }

    RedisLeaderLease(StringRedisTemplate redis, MeterRegistry meterRegistry, String chave, Duration prazo, String idInstancia) {
        this.redis = redis;
        this.chave = chave;
        this.prazo = prazo;
        this.idInstancia = idInstancia;
        Gauge.builder("crypto.leader", this, l -> l.lider ? 1 : 0)
                .description("1 se esta instância é a líder (processa os alertas), 0 se não")
                .register(meterRegistry);
        logger.info("Id desta instância para a liderança: {}", idInstancia);
    }

    // host + pid + sufixo aleatório: legível nos logs e único mesmo com várias cópias na mesma máquina
    private static String gerarIdInstancia() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            host = "desconhecido";
        }
        return host + ":" + ProcessHandle.current().pid() + ":" + UUID.randomUUID().toString().substring(0, 8);
    }

    // synchronized: o ciclo (thread do agendador) e o desligamento (outra thread) não podem se cruzar,
    // senão um ciclo poderia retomar a liderança logo depois de ela ser liberada.
    @Override
    public synchronized boolean tentarLiderar() {
        if (encerrando) {
            registrarTransicao(false);
            return false;
        }
        boolean agora;
        try {
            Long resultado = redis.execute(TENTAR_LIDERAR, List.of(chave), idInstancia, String.valueOf(prazo.toMillis()));
            agora = resultado != null && resultado == 1L;
        } catch (RuntimeException e) {
            logger.error("Redis indisponível, esta instância não vai processar alertas até ele voltar: {}", e.getMessage());
            agora = false;
        }
        registrarTransicao(agora);
        return agora;
    }

    /** Aplicação desligando: deixa de disputar a liderança e libera para outra instância assumir já. */
    @EventListener(ContextClosedEvent.class)
    public synchronized void aoEncerrarAplicacao() {
        encerrando = true;
        liberar();
    }

    @Override
    public synchronized void liberar() {
        if (!lider) {
            return;
        }
        try {
            redis.execute(LIBERAR, List.of(chave), idInstancia);
            logger.info("Liderança liberada ({})", idInstancia);
        } catch (RuntimeException e) {
            logger.warn("Não consegui liberar a liderança, ela expira sozinha em até {}: {}", prazo, e.getMessage());
        }
        lider = false;
    }

    private void registrarTransicao(boolean agora) {
        if (agora && !lider) {
            logger.info("Esta instância ASSUMIU a liderança ({}): passa a processar os alertas", idInstancia);
        } else if (!agora && lider) {
            logger.warn("Esta instância PERDEU a liderança ({}): para de processar os alertas", idInstancia);
        }
        lider = agora;
    }

    String idInstancia() {
        return idInstancia;
    }
}
