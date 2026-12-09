package me.deivid.crypto_price_alert.service;

import me.deivid.crypto_price_alert.dto.PriceQuote;
import me.deivid.crypto_price_alert.model.UserAlert;
import me.deivid.crypto_price_alert.repository.UserAlertRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Responsabilidade única: decidir quais alertas dispararam com uma cotação e aplicar
 * o que acontece depois do disparo (notificar e desativar).
 * Motivo para mudar: a regra de disparo ou de pós-disparo.
 */
@Service
public class AlertTriggerService {

    private static final Logger logger = LoggerFactory.getLogger(AlertTriggerService.class);

    private final PriceAlertService priceAlertService;
    private final AlertNotificationService notificationService;
    private final UserAlertRepository userAlertRepository;

    public AlertTriggerService(
            PriceAlertService priceAlertService,
            AlertNotificationService notificationService,
            UserAlertRepository userAlertRepository
    ) {
        this.priceAlertService = priceAlertService;
        this.notificationService = notificationService;
        this.userAlertRepository = userAlertRepository;
    }

    public void processar(PriceQuote quote, List<UserAlert> alerts) {
        alerts.stream()
                .filter(alert -> alert.getSymbol().equals(quote.symbol()))
                .forEach(alert -> {
                    if (priceAlertService.deveNotificar(quote.price(), alert.getPriceLimit(), alert.getAlertType())) {

                        logger.warn(
                                "Chamada função deveNotificar com o preço atual {}, preço limite: {} e tipo de alerta: {}",
                                quote.price(),
                                alert.getPriceLimit(),
                                alert.getAlertType()
                        );

                        notificationService.notificarDisparo(alert, quote.price());

                        alert.setActive(false);
                        userAlertRepository.save(alert);
                    }
                });
    }
}
