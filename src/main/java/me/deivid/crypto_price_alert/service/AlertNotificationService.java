package me.deivid.crypto_price_alert.service;

import me.deivid.crypto_price_alert.model.UserAlert;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * Responsabilidade única: avisar o usuário de que o alerta disparou.
 * Motivo para mudar: o canal ou o texto da notificação (Telegram no roadmap).
 */
@Service
public class AlertNotificationService {

    private static final Logger logger = LoggerFactory.getLogger(AlertNotificationService.class);

    private final EmailService emailService;
    private final String emailRemetenteSistema;

    public AlertNotificationService(
            EmailService emailService,
            @Value("${spring.mail.username}") String emailRemetenteSistema
    ) {
        this.emailService = emailService;
        this.emailRemetenteSistema = emailRemetenteSistema;
    }

    public void notificarDisparo(UserAlert alert, BigDecimal priceCurrent) {
        // COMPORTAMENTO ATUAL (mantido na refatoração): o texto diz "preço definido",
        // mas mostra o preço atual. Corrigir é mudança de comportamento, fica para outro commit.
        emailService.disparaEmail(emailRemetenteSistema,
                alert.getEmail(),
                "Seu alerta para a moeda " + alert.getSymbol() + " bateu o preço definido de " + priceCurrent
        );
        logger.info("Chamada da função enviar para disparar o email");
    }
}
