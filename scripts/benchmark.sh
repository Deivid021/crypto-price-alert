#!/usr/bin/env bash
#
# Mede o tempo de processamento das cotações com uma carga controlada.
#
# Uso:
#   scripts/benchmark.sh <rotulo> [duracao_segundos] [alertas_por_simbolo]
#   ex: scripts/benchmark.sh websocket 300 5
#
#   CYCLE_SECONDS: intervalo entre ciclos da versão medida (padrão 1; até a etapa 3 era 10).
#     ex: CYCLE_SECONDS=10 scripts/benchmark.sh baseline 300 5
#
# Pré-requisitos:
#   - Postgres e Redis no ar (docker compose up -d)
#   - Aplicação recém-iniciada com o perfil benchmark:
#       ./mvnw spring-boot:run -Dspring-boot.run.profiles=benchmark
#     (recém-iniciada para que os percentis cubram só esta execução)
#   - curl e jq instalados
#
# O que ele faz:
#   1. Cria alertas que NUNCA disparam (UP com limite 99.999.999), então
#      nenhum e-mail é enviado, para N símbolos fixos
#   2. Espera um ciclo de aquecimento e tira uma foto das métricas
#   3. Espera a duração pedida e tira outra foto
#   4. Calcula a média exata pela diferença (total / contagem) entre as fotos
#   5. Grava o relatório em docs/benchmark/<rotulo>-<data>.md
#   6. Apaga os alertas que criou (também em caso de erro ou Ctrl+C)

set -euo pipefail

LABEL=${1:?"informe um rótulo, ex: baseline"}
DURATION=${2:-300}
PER_SYMBOL=${3:-5}
BASE_URL=${BASE_URL:-http://localhost:8080}
SYMBOLS=(BTCUSDT ETHUSDT BNBUSDT SOLUSDT XRPUSDT ADAUSDT DOGEUSDT AVAXUSDT LINKUSDT DOTUSDT)
NEVER_TRIGGERS=99999999
CYCLE_SECONDS=${CYCLE_SECONDS:-1}
WARMUP_SECONDS=15
OUT_DIR="$(cd "$(dirname "$0")/.." && pwd)/docs/benchmark"

CREATED_IDS=()

cleanup() {
    if [ ${#CREATED_IDS[@]} -gt 0 ]; then
        echo "Removendo ${#CREATED_IDS[@]} alertas de benchmark..."
        for id in "${CREATED_IDS[@]}"; do
            curl -s -o /dev/null -X DELETE "$BASE_URL/alerts/$id" || true
        done
    fi
}
trap cleanup EXIT

# metric <metrica> <ESTATISTICA> [tag]  -> valor em segundos (unidade base do Micrometer)
metric() {
    local url="$BASE_URL/actuator/metrics/$1"
    [ -n "${3:-}" ] && url="$url?tag=$3"
    curl -sf "$url" | jq -r --arg s "$2" '.measurements[] | select(.statistic == $s) | .value'
}

percentile() {
    curl -sf "$BASE_URL/actuator/metrics/$1.percentile?tag=phi:$2" | jq -r '.measurements[0].value'
}

# métrica que não existe (ex.: versão sem WebSocket) ou sem dados -> "0"
metric_or_zero() { local v; v=$(metric "$@" 2>/dev/null || true); [ -n "$v" ] && [ "$v" != "null" ] && echo "$v" || echo 0; }

ms() { case "$1" in ''|null) echo "—" ;; *) awk -v v="$1" 'BEGIN { printf "%.1f", v * 1000 }' ;; esac; }
div() { awk -v a="$1" -v b="$2" 'BEGIN { if (b == 0) print 0; else printf "%.6f", a / b }'; }
sub() { awk -v a="$1" -v b="$2" 'BEGIN { printf "%.6f", a - b }'; }

# --- 0. checagens ------------------------------------------------------------
if ! curl -sf "$BASE_URL/actuator/metrics/crypto.cycle.duration" > /dev/null; then
    echo "Não encontrei $BASE_URL/actuator/metrics/crypto.cycle.duration." >&2
    echo "A aplicação está rodando com -Dspring-boot.run.profiles=benchmark?" >&2
    exit 1
fi

PRE_EXISTING=$(curl -sf "$BASE_URL/alerts" | jq '[.[] | select(.active)] | length')
PRE_SYMBOLS=$(curl -sf "$BASE_URL/alerts" | jq -r '[.[] | select(.active) | .symbol] | unique | join(", ")')
if [ "$PRE_EXISTING" -gt 0 ]; then
    echo "Aviso: já existem $PRE_EXISTING alertas ativos ($PRE_SYMBOLS). Eles entram na medição."
fi

# --- 1. carga ------------------------------------------------------------------
echo "Criando $PER_SYMBOL alertas para cada um dos ${#SYMBOLS[@]} símbolos..."
for symbol in "${SYMBOLS[@]}"; do
    for _ in $(seq 1 "$PER_SYMBOL"); do
        id=$(curl -sf -X POST "$BASE_URL/alerts" -H 'Content-Type: application/json' \
            -d "{\"email\":\"benchmark@example.invalid\",\"symbol\":\"$symbol\",\"priceLimit\":$NEVER_TRIGGERS,\"alertType\":\"UP\"}" \
            | jq -r '.id')
        CREATED_IDS+=("$id")
    done
done

# --- 2. aquecimento + foto inicial ---------------------------------------------
# Aquecimento fixo: cobre um ciclo de 10s (versões antigas) e, na versão com WebSocket,
# o tempo de assinar os símbolos novos e receber os primeiros preços.
echo "Aquecimento: esperando ${WARMUP_SECONDS}s para os ciclos já estarem com a carga..."
sleep "$WARMUP_SECONDS"

C0=$(metric crypto.cycle.duration COUNT)
T0=$(metric crypto.cycle.duration TOTAL_TIME)
F_C0=$(metric crypto.binance.fetch COUNT)
F_T0=$(metric crypto.binance.fetch TOTAL_TIME)
WS_SRC0=$(metric_or_zero crypto.price.source COUNT source:websocket)
REST_SRC0=$(metric_or_zero crypto.price.source COUNT source:rest)
LAG_C0=$(metric_or_zero crypto.price.lag COUNT)
LAG_T0=$(metric_or_zero crypto.price.lag TOTAL_TIME)
WS_MSG0=$(metric_or_zero crypto.binance.ws.messages COUNT)
WS_REC0=$(metric_or_zero crypto.binance.ws.reconnections COUNT)

# --- 3. medição ----------------------------------------------------------------
echo "Medindo por ${DURATION}s..."
sleep "$DURATION"

C1=$(metric crypto.cycle.duration COUNT)
T1=$(metric crypto.cycle.duration TOTAL_TIME)
F_C1=$(metric crypto.binance.fetch COUNT)
F_T1=$(metric crypto.binance.fetch TOTAL_TIME)
WS_SRC1=$(metric_or_zero crypto.price.source COUNT source:websocket)
REST_SRC1=$(metric_or_zero crypto.price.source COUNT source:rest)
LAG_C1=$(metric_or_zero crypto.price.lag COUNT)
LAG_T1=$(metric_or_zero crypto.price.lag TOTAL_TIME)
WS_MSG1=$(metric_or_zero crypto.binance.ws.messages COUNT)
WS_REC1=$(metric_or_zero crypto.binance.ws.reconnections COUNT)

CYCLES=$(sub "$C1" "$C0" | awk '{ printf "%d", $1 }')
if [ "$CYCLES" -le 0 ]; then
    echo "Nenhum ciclo registrado na janela de medição. Abortando." >&2
    exit 1
fi
FETCHES=$(sub "$F_C1" "$F_C0" | awk '{ printf "%d", $1 }')

CYCLE_MEAN=$(div "$(sub "$T1" "$T0")" "$CYCLES")
FETCH_MEAN=$(div "$(sub "$F_T1" "$F_T0")" "$FETCHES")
FETCH_SUM_PER_CYCLE=$(div "$(sub "$F_T1" "$F_T0")" "$CYCLES")
# Quantas requisições, em média, estavam acontecendo ao mesmo tempo durante o ciclo.
# ~1 = sequencial; acima de 1 = requisições sobrepostas (em paralelo).
OVERLAP=$(div "$FETCH_SUM_PER_CYCLE" "$CYCLE_MEAN")

FROM_WS=$(sub "$WS_SRC1" "$WS_SRC0" | awk '{ printf "%d", $1 }')
FROM_REST=$(sub "$REST_SRC1" "$REST_SRC0" | awk '{ printf "%d", $1 }')
LAG_COUNT=$(sub "$LAG_C1" "$LAG_C0" | awk '{ printf "%d", $1 }')
LAG_MEAN=$(div "$(sub "$LAG_T1" "$LAG_T0")" "$LAG_COUNT")
WS_MSGS=$(sub "$WS_MSG1" "$WS_MSG0" | awk '{ printf "%d", $1 }')
WS_RECONNECTS=$(sub "$WS_REC1" "$WS_REC0" | awk '{ printf "%d", $1 }')
# Atraso médio entre o preço mudar na Binance e o alerta ser avaliado:
# - com WebSocket: crypto.price.lag (do evento na Binance até o ciclo usar o preço, já inclui
#   rede e espera pelo ciclo, MEDIDO) + duração do ciclo;
# - só REST (versões antigas): espera pelo próximo ciclo (metade do intervalo, ESTIMADO) + duração do ciclo.
if [ "$LAG_COUNT" -gt 0 ]; then
    DETECT_MEAN=$(awk -v l="$LAG_MEAN" -v c="$CYCLE_MEAN" 'BEGIN { printf "%.6f", l + c }')
else
    DETECT_MEAN=$(awk -v i="$CYCLE_SECONDS" -v c="$CYCLE_MEAN" 'BEGIN { printf "%.6f", i / 2 + c }')
fi

# --- 4. relatório --------------------------------------------------------------
mkdir -p "$OUT_DIR"
STAMP=$(date +%Y%m%d-%H%M)
REPORT="$OUT_DIR/$LABEL-$STAMP.md"
COMMIT=$(git rev-parse --short HEAD 2>/dev/null || echo "?")
DIRTY=$(git diff --quiet 2>/dev/null && echo "" || echo " (com alterações não commitadas)")

{
    echo "# Benchmark: $LABEL"
    echo
    echo "- **Data:** $(date '+%Y-%m-%d %H:%M')"
    echo "- **Commit:** \`$COMMIT\`$DIRTY"
    echo "- **Java:** $(java -version 2>&1 | head -1)"
    echo "- **CPU:** $(grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2 | xargs || uname -m)"
    echo "- **Carga:** ${#SYMBOLS[@]} símbolos × $PER_SYMBOL alertas = ${#CREATED_IDS[@]} alertas de benchmark (nenhum dispara)"
    echo "- **Alertas ativos pré-existentes:** $PRE_EXISTING ${PRE_SYMBOLS:+($PRE_SYMBOLS)}"
    echo "- **Janela de medição:** ${DURATION}s, $CYCLES ciclos, $FETCHES requisições à Binance"
    echo
    echo "## Tempo de processamento por ciclo (\`crypto.cycle.duration\`)"
    echo
    echo "| Média | p50 | p95 | p99 | Máx |"
    echo "|---|---|---|---|---|"
    echo "| $(ms "$CYCLE_MEAN") ms | $(ms "$(percentile crypto.cycle.duration 0.5)") ms | $(ms "$(percentile crypto.cycle.duration 0.95)") ms | $(ms "$(percentile crypto.cycle.duration 0.99)") ms | $(ms "$(metric crypto.cycle.duration MAX)") ms |"
    echo
    echo "Rede vs. ciclo:"
    echo
    echo "| | Por ciclo |"
    echo "|---|---|"
    echo "| Soma dos tempos de requisição à Binance | $(ms "$FETCH_SUM_PER_CYCLE") ms |"
    echo "| Duração média do ciclo | $(ms "$CYCLE_MEAN") ms |"
    echo "| Sobreposição (soma ÷ duração) | $(awk -v v="$OVERLAP" 'BEGIN { printf "%.2f", v }')× |"
    echo
    echo "Sobreposição perto de 1× significa requisições em sequência (o ciclo dura a soma delas)."
    echo "Acima de 1×, as requisições estão acontecendo ao mesmo tempo."
    echo
    echo "## Requisição à Binance por símbolo (\`crypto.binance.fetch\`)"
    echo
    echo "Média geral por requisição: **$(ms "$FETCH_MEAN") ms**"
    echo
    echo "| Símbolo | p50 | p95 | Máx |"
    echo "|---|---|---|---|"
    for symbol in "${SYMBOLS[@]}"; do
        p50=$(curl -sf "$BASE_URL/actuator/metrics/crypto.binance.fetch.percentile?tag=phi:0.5&tag=symbol:$symbol" | jq -r '.measurements[0].value')
        p95=$(curl -sf "$BASE_URL/actuator/metrics/crypto.binance.fetch.percentile?tag=phi:0.95&tag=symbol:$symbol" | jq -r '.measurements[0].value')
        max=$(metric crypto.binance.fetch MAX "symbol:$symbol")
        echo "| $symbol | $(ms "$p50") ms | $(ms "$p95") ms | $(ms "$max") ms |"
    done
    echo
    echo "## Origem do preço"
    echo
    echo "| | Na janela |"
    echo "|---|---|"
    echo "| Cotações vindas do WebSocket (\`crypto.price.source\`) | $FROM_WS |"
    echo "| Cotações vindas do REST (reserva) | $FROM_REST |"
    echo "| Preços recebidos pelo WebSocket (\`crypto.binance.ws.messages\`) | $WS_MSGS |"
    echo "| Reconexões do WebSocket | $WS_RECONNECTS |"
    echo "| Preços novos usados pelo ciclo | $LAG_COUNT |"
    echo "| Atraso médio: evento na Binance → ciclo usar o preço (\`crypto.price.lag\`) | $(ms "$LAG_MEAN") ms |"
    echo "| Atraso p95 | $(ms "$(percentile crypto.price.lag 0.95 2>/dev/null || true)") ms |"
    echo
    echo "## Latência de detecção"
    echo
    echo "Tempo entre o preço mudar na Binance e o alerta ser avaliado com ele."
    echo
    if [ "$LAG_COUNT" -gt 0 ]; then
        echo "- **Média (medida):** $(ms "$DETECT_MEAN") ms = $(ms "$LAG_MEAN") ms de atraso até o ciclo usar o preço + $(ms "$CYCLE_MEAN") ms de ciclo"
        echo "- O atraso é medido com o horário do evento enviado pela Binance (campo \`E\`): depende do relógio da máquina estar sincronizado (NTP)."
    else
        echo "- **Média (estimada):** $(ms "$DETECT_MEAN") ms = $((CYCLE_SECONDS * 1000 / 2)) ms de espera pelo próximo ciclo (metade do intervalo de ${CYCLE_SECONDS}s) + $(ms "$CYCLE_MEAN") ms de ciclo"
    fi
    echo
    echo "## Notas de método"
    echo
    echo "- A média é exata: diferença de TOTAL_TIME / diferença de COUNT entre as duas fotos."
    echo "- Percentis e máximo vêm da janela do Micrometer (últimos 20-30 min). Por isso a aplicação deve ser recém-iniciada."
    echo "- Os tempos dependem da rede até a Binance. Compare execuções feitas na mesma máquina e rede."
} > "$REPORT"

echo
cat "$REPORT"
echo
echo "Relatório salvo em $REPORT"
