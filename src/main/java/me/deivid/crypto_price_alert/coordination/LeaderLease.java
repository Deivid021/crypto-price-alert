package me.deivid.crypto_price_alert.coordination;

/**
 * Liderança entre instâncias: quando a aplicação roda em várias cópias (escala horizontal),
 * só UMA delas, a líder, deve processar os alertas. Senão cada cópia mandaria o mesmo e-mail.
 *
 * É uma interface para o ciclo não depender de COMO a liderança é decidida (hoje, Redis).
 */
public interface LeaderLease {

    /**
     * Tenta ser (ou continuar sendo) a líder. Se já for, renova o prazo do lease.
     * @return true se esta instância é a líder agora
     */
    boolean tentarLiderar();

    /** Abre mão da liderança, se for a líder, para outra instância assumir na hora. */
    void liberar();
}
