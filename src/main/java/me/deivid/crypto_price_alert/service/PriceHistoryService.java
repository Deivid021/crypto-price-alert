package me.deivid.crypto_price_alert.service;

import me.deivid.crypto_price_alert.dto.PriceQuote;
import me.deivid.crypto_price_alert.model.CryptoPrice;
import me.deivid.crypto_price_alert.repository.CryptoPriceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Responsabilidade única: registrar a cotação recebida (histórico no Postgres e último preço no Redis).
 * Motivo para mudar: onde e com que frequência os preços são guardados.
 */
@Service
public class PriceHistoryService {

    private static final Logger logger = LoggerFactory.getLogger(PriceHistoryService.class);

    private final CryptoPriceRepository cryptoPriceRepository;
    private final PriceCacheService priceCacheService;

    public PriceHistoryService(CryptoPriceRepository cryptoPriceRepository, PriceCacheService priceCacheService) {
        this.cryptoPriceRepository = cryptoPriceRepository;
        this.priceCacheService = priceCacheService;
    }

    public void registrar(PriceQuote quote) {
        CryptoPrice entityCryptoPrice = new CryptoPrice();
        entityCryptoPrice.setSymbol(quote.symbol());
        entityCryptoPrice.setPrice(quote.price());

        cryptoPriceRepository.save(entityCryptoPrice);
        logger.info("Salvo no banco a moeda: {} com o preço: {}", quote.symbol(), quote.price());

        priceCacheService.savePrice(quote.symbol(), quote.price());
        logger.info("Salvo no cache do redis a moeda: {} com o preço: {}", quote.symbol(), quote.price());
    }
}
