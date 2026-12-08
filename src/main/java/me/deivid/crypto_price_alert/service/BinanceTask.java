package me.deivid.crypto_price_alert.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import me.deivid.crypto_price_alert.dto.BinanceDTO;
import me.deivid.crypto_price_alert.model.CryptoPrice;
import me.deivid.crypto_price_alert.model.UserAlert;
import me.deivid.crypto_price_alert.repository.CryptoPriceRepository;
import me.deivid.crypto_price_alert.repository.UserAlertRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;

@Component
public class BinanceTask {

    // Janela das estatísticas de percentil/máximo dos timers: o Micrometer guarda
    // 3 buffers que giram a cada 10 min, então os percentis cobrem os últimos 20-30 min.
    private static final Duration JANELA_ESTATISTICA = Duration.ofMinutes(30);
    private static final int BUFFERS_ESTATISTICA = 3;

    private final CryptoPriceRepository cryptoPriceRepository;
    private final UserAlertRepository userAlertRepository;
    private final EmailService emailService;
    private final PriceAlertService priceAlertService;
    private final PriceCacheService priceCacheService;
    private final MeterRegistry meterRegistry;
    private final Timer cycleTimer;

    public BinanceTask (
            CryptoPriceRepository cryptoPriceRepository,
            UserAlertRepository userAlertRepository,
            EmailService emailService,
            PriceAlertService priceAlertService,
            PriceCacheService priceCacheService,
            MeterRegistry meterRegistry
    ) {
        this.cryptoPriceRepository = cryptoPriceRepository;
        this.userAlertRepository = userAlertRepository;
        this.emailService = emailService;
        this.priceAlertService = priceAlertService;
        this.priceCacheService = priceCacheService;
        this.meterRegistry = meterRegistry;
        this.cycleTimer = Timer.builder("crypto.cycle.duration")
                .description("Tempo total de um ciclo: buscar alertas, consultar a Binance e processar todas as cotações")
                .publishPercentiles(0.5, 0.95, 0.99)
                .distributionStatisticExpiry(JANELA_ESTATISTICA)
                .distributionStatisticBufferLength(BUFFERS_ESTATISTICA)
                .register(meterRegistry);
    }

    private static final Logger logger =
            LoggerFactory.getLogger(BinanceTask.class);

    @Value("${spring.mail.username}")
    private String emailRemetenteSistema;

    RestTemplate restTemplate = new RestTemplate();

    @Scheduled(fixedRate = 10000)
    public void executeTask() {
        cycleTimer.record(this::consultarEProcessarCotacoes);
    }

    private Timer fetchTimer(String symbol) {
        // register() devolve o timer já existente quando nome + tags se repetem
        return Timer.builder("crypto.binance.fetch")
                .description("Tempo da requisição REST à Binance, por símbolo")
                .tag("symbol", symbol)
                .publishPercentiles(0.5, 0.95, 0.99)
                .distributionStatisticExpiry(JANELA_ESTATISTICA)
                .distributionStatisticBufferLength(BUFFERS_ESTATISTICA)
                .register(meterRegistry);
    }

    private void consultarEProcessarCotacoes() {

        logger.info("Iniciando consulta na Binance");

        List<UserAlert> alerts = userAlertRepository.findByActiveTrue();

        List<String> symbols = alerts.stream()
                                    .map(UserAlert::getSymbol)
                                    .distinct()
                                    .toList();

        for (String symbolUser : symbols) {

            String UrlApi = "https://api.binance.com/api/v3/ticker/price?symbol=" + symbolUser;
            BinanceDTO responseBinance = fetchTimer(symbolUser)
                    .record(() -> restTemplate.getForObject(UrlApi, BinanceDTO.class));

            BigDecimal priceCurrent = new BigDecimal(responseBinance.getPrice());
            String symbolCurrent = responseBinance.getSymbol();
            logger.info("Informações recebidas da Binance, Preço: {} e Moeda: {}", priceCurrent, symbolCurrent);

            alerts.stream()
                    .filter(alert -> alert.getSymbol().equals(symbolCurrent))
                    .forEach(alert -> {
                        if (priceAlertService.deveNotificar(priceCurrent, alert.getPriceLimit(), alert.getAlertType())) {

                            logger.warn(
                                    "Chamada função deveNotificar com o preço atual {}, preço limite: {} e tipo de alerta: {}",
                                    priceCurrent,
                                    alert.getPriceLimit(),
                                    alert.getAlertType()
                            );

                            emailService.disparaEmail(emailRemetenteSistema,
                                    alert.getEmail(),
                                    "Seu alerta para a moeda " + alert.getSymbol() + " bateu o preço definido de " + priceCurrent
                            );
                            logger.info("Chamada da função enviar para disparar o email");

                            alert.setActive(false);
                            userAlertRepository.save(alert);
                        }
                    });

            CryptoPrice entityCryptoPrice = new CryptoPrice();
            entityCryptoPrice.setSymbol(symbolCurrent);
            entityCryptoPrice.setPrice(priceCurrent);

            cryptoPriceRepository.save(entityCryptoPrice);
            logger.info(
                    "Salvo no banco a moeda: {} com o preço: {}",
                    symbolCurrent,
                    priceCurrent
            );

            priceCacheService.savePrice(symbolCurrent, priceCurrent);
            logger.info(
                    "Salvo no cache do redis a moeda: {} com o preço: {}",
                    symbolCurrent,
                    priceCurrent
            );

        }
    }
}