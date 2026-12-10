# Teste com várias instâncias

- **Data:** 2026-12-10 20:47
- **Commit:** `225eb33` (com alterações não commitadas)
- **Instâncias:** 2 (portas 8080 e 8081), mesmo Postgres e mesmo Redis
- **E-mail:** Mailpit (SMTP falso), nenhum e-mail real enviado
- **Alertas:** BTCUSDT acima de 1 (disparam no primeiro ciclo), um destinatário diferente por alerta

| Cenário | Alertas | E-mails esperados (acumulado) | Recebidos | Destinatários distintos | Tempo até o último e-mail |
|---|---|---|---|---|---|
| 1. Duas instâncias no ar, alertas criados pelas duas | 6 | 6 | 6 ✅ | 6 | 1670 ms |
| 2. Líder morta com `kill -9` | 3 | 9 | | | 15348 ms |
| 3. Líder desligada normalmente (SIGTERM) | 3 | 12 | 12 ✅ | 12 ✅ | 1900 ms |

- Líderes ao mesmo tempo no início: **1** ✅
- Líder inicial: 8080. Depois do `kill -9`, assumiu: 8081.
- A instância que voltou depois da queda virou líder na hora? **não** (esperado: não, a líder atual continua)

## Como ler os tempos

- **Cenário 2 (queda brusca):** a líder morta não libera o lease; a outra só assume quando ele
  expira (prazo de 15 s desde a última renovação). Por isso o tempo fica perto disso.
- **Cenário 3 (desligamento normal):** a líder apaga o lease ao desligar (`@PreDestroy`), então a
  outra assume no ciclo seguinte (1 s).
- Em todos os cenários o tempo inclui o primeiro ciclo da nova líder, que ainda não tem
  WebSocket aberto e busca o preço via REST.
