package me.deivid.crypto_price_alert.service;

import me.deivid.crypto_price_alert.dto.PriceQuote;
import me.deivid.crypto_price_alert.model.CryptoPrice;
import me.deivid.crypto_price_alert.repository.CryptoPriceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Responsabilidade única: registrar a cotação recebida (histórico no Postgres e último preço no Redis).
 * Motivo para mudar: onde e com que frequência os preços são guardados.
 *
 * O ciclo roda a cada 1s, mas o histórico no Postgres continua com um registro por símbolo a cada
 * {@code intervaloHistorico} (10s por padrão, o mesmo de antes do WebSocket): gravar a cada ciclo
 * multiplicaria a tabela por 10 sem ganho para quem consulta o histórico.
 * O Redis guarda só o último preço (sobrescreve a chave), então é atualizado em todo ciclo.
 */
@Service
public class PriceHistoryService {

    private static final Logger logger = LoggerFactory.getLogger(PriceHistoryService.class);

    private final CryptoPriceRepository cryptoPriceRepository;
    private final PriceCacheService priceCacheService;
    private final Duration intervaloHistorico;
    private final Clock clock;
    private final Map<String, Instant> ultimaGravacao = new ConcurrentHashMap<>();

    public PriceHistoryService(
            CryptoPriceRepository cryptoPriceRepository,
            PriceCacheService priceCacheService,
            @Value("${crypto.history.interval:10s}") Duration intervaloHistorico,
            Clock clock
    ) {
        this.cryptoPriceRepository = cryptoPriceRepository;
        this.priceCacheService = priceCacheService;
        this.intervaloHistorico = intervaloHistorico;
        this.clock = clock;
    }

    public void registrar(PriceQuote quote) {
        Instant agora = clock.instant();
        Instant anterior = ultimaGravacao.get(quote.symbol());
        if (anterior == null || !agora.isBefore(anterior.plus(intervaloHistorico))) {
            CryptoPrice entityCryptoPrice = new CryptoPrice();
            entityCryptoPrice.setSymbol(quote.symbol());
            entityCryptoPrice.setPrice(quote.price());

            cryptoPriceRepository.save(entityCryptoPrice);
            ultimaGravacao.put(quote.symbol(), agora);
            logger.info("Salvo no banco a moeda: {} com o preço: {}", quote.symbol(), quote.price());
        }

        priceCacheService.savePrice(quote.symbol(), quote.price());
        logger.debug("Salvo no cache do redis a moeda: {} com o preço: {}", quote.symbol(), quote.price());
    }
}
