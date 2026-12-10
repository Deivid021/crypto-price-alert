# Benchmark: websocket

- **Data:** 2026-12-09 21:38
- **Commit:** `ee04a98` (com alterações não commitadas)
- **Java:** openjdk version "21.0.13.1" 2026-11-17
- **CPU:** 13th Gen Intel(R) Core(TM) i5-13420H
- **Carga:** 10 símbolos × 5 alertas = 50 alertas de benchmark (nenhum dispara)
- **Alertas ativos pré-existentes:** 0 
- **Janela de medição:** 300s, 301 ciclos, 640 requisições à Binance

## Tempo de processamento por ciclo (`crypto.cycle.duration`)

| Média | p50 | p95 | p99 | Máx |
|---|---|---|---|---|
| 353.2 ms | 301.9 ms | 838.8 ms | 1140.8 ms | 1425.2 ms |

Rede vs. ciclo:

| | Por ciclo |
|---|---|
| Soma dos tempos de requisição à Binance | 755.3 ms |
| Duração média do ciclo | 353.2 ms |
| Sobreposição (soma ÷ duração) | 2.14× |

Sobreposição perto de 1× significa requisições em sequência (o ciclo dura a soma delas).
Acima de 1×, as requisições estão acontecendo ao mesmo tempo.

## Requisição à Binance por símbolo (`crypto.binance.fetch`)

Média geral por requisição: **355.2 ms**

| Símbolo | p50 | p95 | Máx |
|---|---|---|---|
| BTCUSDT | 285.2 ms | 788.5 ms | 801.3 ms |
| ETHUSDT | 285.2 ms | 788.5 ms | 797.8 ms |
| BNBUSDT | 285.2 ms | 788.5 ms | 805.1 ms |
| SOLUSDT | 285.2 ms | 788.5 ms | 789.2 ms |
| XRPUSDT | 285.2 ms | 788.5 ms | 804.3 ms |
| ADAUSDT | 285.2 ms | 788.5 ms | 1401.1 ms |
| DOGEUSDT | 285.2 ms | 822.1 ms | 946.9 ms |
| AVAXUSDT | 285.2 ms | 788.5 ms | 1401.6 ms |
| LINKUSDT | 285.2 ms | 822.1 ms | 1402.1 ms |
| DOTUSDT | 285.2 ms | 822.1 ms | 1401.7 ms |

## Origem do preço

| | Na janela |
|---|---|
| Cotações vindas do WebSocket (`crypto.price.source`) | 2364 |
| Cotações vindas do REST (reserva) | 636 |
| Preços recebidos pelo WebSocket (`crypto.binance.ws.messages`) | 1552 |
| Reconexões do WebSocket | 0 |
| Idade média do preço do WebSocket ao ser usado (`crypto.price.age`) | 1206.2 ms |
| Idade do preço p95 | 3758.1 ms |

## Latência de detecção

Tempo entre o preço mudar na Binance e o ciclo avaliar os alertas com ele:
espera pelo próximo ciclo (0 a 1s, média de metade) + idade do preço + duração do ciclo.

- **Média:** 2059.4 ms (500 ms de espera + 1206.2 ms de idade + 353.2 ms de ciclo)
- **Pior caso aproximado:** 1 s + idade p95 + ciclo máx.

## Notas de método

- A média é exata: diferença de TOTAL_TIME / diferença de COUNT entre as duas fotos.
- Percentis e máximo vêm da janela do Micrometer (últimos 20-30 min). Por isso a aplicação deve ser recém-iniciada.
- Os tempos dependem da rede até a Binance. Compare execuções feitas na mesma máquina e rede.
