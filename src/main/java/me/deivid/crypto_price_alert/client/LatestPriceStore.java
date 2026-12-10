package me.deivid.crypto_price_alert.client;

import me.deivid.crypto_price_alert.dto.PriceQuote;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Responsabilidade única: guardar o último preço recebido de cada símbolo.
 * Motivo para mudar: onde o último preço fica guardado.
 *
 * Regra de validade: um preço aqui vale enquanto a conexão que o entregou estiver viva.
 * A Binance só manda mensagem quando o preço muda; ficar sem mensagem significa "não mudou",
 * não "preço velho". Por isso o BinancePriceStream limpa este store quando a conexão cai
 * e remove os símbolos cuja assinatura foi cancelada.
 *
 * Fica em memória (e não no Redis) porque é escrito a cada mensagem do WebSocket e lido a cada
 * ciclo: ir ao Redis seria uma ida e volta de rede em cada uma dessas operações.
 * ConcurrentHashMap porque quem escreve (thread do WebSocket) não é quem lê (thread do ciclo).
 */
@Component
public class LatestPriceStore {

    /**
     * @param idade    há quanto tempo o preço chegou aqui
     * @param eventoEm quando o preço foi gerado na Binance (campo "E" da mensagem)
     */
    public record CotacaoRecente(PriceQuote quote, Duration idade, Instant eventoEm) {}

    private record Recebida(PriceQuote quote, Instant recebidaEm, Instant eventoEm) {}

    private final Map<String, Recebida> ultimas = new ConcurrentHashMap<>();
    private final Clock clock;

    public LatestPriceStore(Clock clock) {
        this.clock = clock;
    }

    public void atualizar(PriceQuote quote, Instant eventoEm) {
        ultimas.put(quote.symbol(), new Recebida(quote, clock.instant(), eventoEm));
    }

    public void remover(Collection<String> symbols) {
        symbols.forEach(ultimas::remove);
    }

    public void limpar() {
        ultimas.clear();
    }

    /**
     * O último preço do símbolo, se houver. {@code idadeMaxima} é só uma trava de segurança:
     * quem garante que o preço é atual é a conexão estar viva (ver regra de validade acima).
     */
    public Optional<CotacaoRecente> recente(String symbol, Duration idadeMaxima) {
        Recebida recebida = ultimas.get(symbol);
        if (recebida == null) {
            return Optional.empty();
        }
        Duration idade = Duration.between(recebida.recebidaEm(), clock.instant());
        if (idade.compareTo(idadeMaxima) > 0) {
            return Optional.empty();
        }
        return Optional.of(new CotacaoRecente(recebida.quote(), idade, recebida.eventoEm()));
    }
}
