#!/usr/bin/env bash
#
# Prova, com a aplicação de verdade, que rodar várias instâncias não duplica e-mail
# e que outra instância assume quando a líder cai.
#
# Uso:
#   scripts/teste-multi-instancia.sh
#
# Pré-requisitos:
#   - Postgres, Redis e Mailpit no ar: docker compose --profile mail up -d
#   - Portas 8080 e 8081 livres (nenhuma outra cópia da aplicação rodando)
#   - curl e jq instalados
#
# O que ele faz:
#   1. Empacota a aplicação e sobe DUAS instâncias (8080 e 8081) apontando para o Mailpit
#      (SMTP falso: nenhum e-mail real sai). Banco e Redis são compartilhados.
#   2. Cria alertas que disparam na hora (BTCUSDT acima de 1), metade por cada instância,
#      e confere que chegou exatamente UM e-mail por alerta.
#   3. Mata a líder com kill -9 (queda brusca), cria mais alertas e mede quanto tempo a outra
#      leva para assumir e mandar os e-mails.
#   4. Sobe de novo a instância derrubada, desliga a líder normalmente (SIGTERM) e mede de novo.
#   5. Grava o relatório em docs/benchmark/multi-instancia-<data>.md
#   6. Apaga os alertas criados e derruba as instâncias (também em caso de erro ou Ctrl+C)

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

MAILPIT=${MAILPIT:-http://localhost:8025}
PORTS=(8080 8081)
LOG_DIR="$ROOT/target/multi-instancia"
OUT_DIR="$ROOT/docs/benchmark"
APP_ARGS=(
    --spring.profiles.active=benchmark
    --spring.mail.host=localhost
    --spring.mail.port=1025
    --spring.mail.username=alertas@crypto.local
    --spring.mail.properties.mail.smtp.auth=false
    --spring.mail.properties.mail.smtp.starttls.enable=false
)

declare -A PID
CREATED_IDS=()
ALERT_SEQ=0

cleanup() {
    for port in "${PORTS[@]}"; do
        if [ -n "${PID[$port]:-}" ] && kill -0 "${PID[$port]}" 2>/dev/null; then
            for id in "${CREATED_IDS[@]}"; do
                curl -s -o /dev/null -X DELETE "http://localhost:$port/alerts/$id" || true
            done
            CREATED_IDS=()
            break
        fi
    done
    for port in "${PORTS[@]}"; do
        [ -n "${PID[$port]:-}" ] && kill "${PID[$port]}" 2>/dev/null || true
    done
    wait 2>/dev/null || true
}
trap cleanup EXIT

now_ms() { date +%s%3N; }

start_instance() {
    local port=$1
    java -jar "$JAR" --server.port="$port" "${APP_ARGS[@]}" >> "$LOG_DIR/$port.log" 2>&1 &
    PID[$port]=$!
}

wait_up() {
    local port=$1 deadline=$(( $(date +%s) + 90 ))
    until curl -sf "http://localhost:$port/actuator/health" > /dev/null; do
        [ "$(date +%s)" -gt "$deadline" ] && { echo "Instância $port não subiu. Veja $LOG_DIR/$port.log" >&2; exit 1; }
        sleep 1
    done
}

is_leader() {
    local v
    v=$(curl -sf "http://localhost:$1/actuator/metrics/crypto.leader" | jq -r '.measurements[0].value' 2>/dev/null || echo 0)
    [ "$v" = "1.0" ]
}

# porta da instância líder (espera até alguma assumir)
wait_leader() {
    local deadline=$(( $(date +%s) + 30 ))
    while true; do
        for port in "${PORTS[@]}"; do
            if kill -0 "${PID[$port]}" 2>/dev/null && is_leader "$port"; then
                echo "$port"
                return
            fi
        done
        [ "$(date +%s)" -gt "$deadline" ] && { echo "Nenhuma instância assumiu a liderança." >&2; exit 1; }
        sleep 0.5
    done
}

other_port() { [ "$1" = "8080" ] && echo 8081 || echo 8080; }

create_alert() {
    local port=$1 id
    ALERT_SEQ=$((ALERT_SEQ + 1))
    id=$(curl -sf -X POST "http://localhost:$port/alerts" -H 'Content-Type: application/json' \
        -d "{\"email\":\"teste-$ALERT_SEQ@crypto.local\",\"symbol\":\"BTCUSDT\",\"priceLimit\":1,\"alertType\":\"UP\"}" \
        | jq -r '.id')
    CREATED_IDS+=("$id")
}

emails_total() { curl -sf "$MAILPIT/api/v1/messages?limit=1000" | jq '.total'; }
emails_distinct() { curl -sf "$MAILPIT/api/v1/messages?limit=1000" | jq '[.messages[].To[0].Address] | unique | length'; }

# espera chegar a N e-mails; imprime quantos ms levou desde $2
wait_emails() {
    local expected=$1 since=$2 deadline=$(( $(date +%s) + 60 ))
    until [ "$(emails_total)" -ge "$expected" ]; do
        [ "$(date +%s)" -gt "$deadline" ] && { echo "Esperava $expected e-mails, chegaram $(emails_total)." >&2; exit 1; }
        sleep 0.2
    done
    echo $(( $(now_ms) - since ))
}

# --- 0. checagens e preparo ------------------------------------------------------
curl -sf "$MAILPIT/api/v1/messages" > /dev/null || { echo "Mailpit fora do ar: docker compose --profile mail up -d" >&2; exit 1; }
for port in "${PORTS[@]}"; do
    if curl -s -o /dev/null "http://localhost:$port"; then
        echo "A porta $port já está em uso. Pare a aplicação antes de rodar este teste." >&2; exit 1
    fi
done

echo "Empacotando a aplicação..."
./mvnw -q -DskipTests package
JAR=$(ls target/crypto-price-alert-*.jar | grep -v plain | head -1)
rm -rf "$LOG_DIR" && mkdir -p "$LOG_DIR"

echo "Subindo as instâncias 8080 e 8081..."
for port in "${PORTS[@]}"; do start_instance "$port"; done
for port in "${PORTS[@]}"; do wait_up "$port"; done

LEADER=$(wait_leader)
FOLLOWER=$(other_port "$LEADER")
LEADERS_AT_START=0
for port in "${PORTS[@]}"; do is_leader "$port" && LEADERS_AT_START=$((LEADERS_AT_START + 1)); done
echo "Líder: $LEADER. Reserva: $FOLLOWER."
curl -sf -X DELETE "$MAILPIT/api/v1/messages" > /dev/null

# --- 1. duas instâncias, alertas criados pelas duas -------------------------------
echo "Cenário 1: 6 alertas que disparam na hora, criados metade em cada instância..."
T0=$(now_ms)
for i in 1 2 3; do create_alert 8080; create_alert 8081; done
S1_MS=$(wait_emails 6 "$T0")
sleep 5   # dá tempo para um eventual e-mail duplicado aparecer
S1_TOTAL=$(emails_total); S1_DISTINCT=$(emails_distinct)

# --- 2. queda brusca da líder ------------------------------------------------------
echo "Cenário 2: kill -9 na líder ($LEADER) e 3 alertas novos na reserva ($FOLLOWER)..."
kill -9 "${PID[$LEADER]}"; wait "${PID[$LEADER]}" 2>/dev/null || true
T0=$(now_ms)
for i in 1 2 3; do create_alert "$FOLLOWER"; done
S2_MS=$(wait_emails 9 "$T0")
S2_NEW_LEADER=$(wait_leader)
CRASHED=$LEADER

# --- 3. desligamento normal da líder -----------------------------------------------
echo "Cenário 3: sobe de novo a $CRASHED, depois desliga a líder ($S2_NEW_LEADER) com SIGTERM..."
start_instance "$CRASHED"
wait_up "$CRASHED"
sleep 3
S3_RESTARTED_IS_LEADER=$(is_leader "$CRASHED" && echo sim || echo não)
kill -TERM "${PID[$S2_NEW_LEADER]}"; wait "${PID[$S2_NEW_LEADER]}" 2>/dev/null || true
T0=$(now_ms)
for i in 1 2 3; do create_alert "$CRASHED"; done
S3_MS=$(wait_emails 12 "$T0")
sleep 5
FINAL_TOTAL=$(emails_total); FINAL_DISTINCT=$(emails_distinct)

# --- 4. relatório ---------------------------------------------------------------------
ok() { [ "$1" = "$2" ] && echo "✅" || echo "❌"; }
mkdir -p "$OUT_DIR"
REPORT="$OUT_DIR/multi-instancia-$(date +%Y%m%d-%H%M).md"
COMMIT=$(git rev-parse --short HEAD 2>/dev/null || echo "?")
DIRTY=$(git diff --quiet 2>/dev/null && echo "" || echo " (com alterações não commitadas)")
{
    echo "# Teste com várias instâncias"
    echo
    echo "- **Data:** $(date '+%Y-%m-%d %H:%M')"
    echo "- **Commit:** \`$COMMIT\`$DIRTY"
    echo "- **Instâncias:** 2 (portas 8080 e 8081), mesmo Postgres e mesmo Redis"
    echo "- **E-mail:** Mailpit (SMTP falso), nenhum e-mail real enviado"
    echo "- **Alertas:** BTCUSDT acima de 1 (disparam no primeiro ciclo), um destinatário diferente por alerta"
    echo
    echo "| Cenário | Alertas | E-mails esperados (acumulado) | Recebidos | Destinatários distintos | Tempo até o último e-mail |"
    echo "|---|---|---|---|---|---|"
    echo "| 1. Duas instâncias no ar, alertas criados pelas duas | 6 | 6 | $S1_TOTAL $(ok "$S1_TOTAL" 6) | $S1_DISTINCT | $S1_MS ms |"
    echo "| 2. Líder morta com \`kill -9\` | 3 | 9 | | | $S2_MS ms |"
    echo "| 3. Líder desligada normalmente (SIGTERM) | 3 | 12 | $FINAL_TOTAL $(ok "$FINAL_TOTAL" 12) | $FINAL_DISTINCT $(ok "$FINAL_DISTINCT" 12) | $S3_MS ms |"
    echo
    echo "- Líderes ao mesmo tempo no início: **$LEADERS_AT_START** $(ok "$LEADERS_AT_START" 1)"
    echo "- Líder inicial: $LEADER. Depois do \`kill -9\`, assumiu: $S2_NEW_LEADER."
    echo "- A instância que voltou depois da queda virou líder na hora? **$S3_RESTARTED_IS_LEADER** (esperado: não, a líder atual continua)"
    echo
    echo "## Como ler os tempos"
    echo
    echo "- **Cenário 2 (queda brusca):** a líder morta não libera o lease; a outra só assume quando ele"
    echo "  expira (prazo de 15 s desde a última renovação). Por isso o tempo fica perto disso."
    echo "- **Cenário 3 (desligamento normal):** a líder apaga o lease ao desligar (\`@PreDestroy\`), então a"
    echo "  outra assume no ciclo seguinte (1 s)."
    echo "- Em todos os cenários o tempo inclui o primeiro ciclo da nova líder, que ainda não tem"
    echo "  WebSocket aberto e busca o preço via REST."
} > "$REPORT"

echo
cat "$REPORT"
echo
echo "Relatório salvo em $REPORT"
echo "Logs das instâncias em $LOG_DIR"
