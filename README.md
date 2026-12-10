# Crypto Price Alert

Monitora cotações de criptomoedas na Binance e envia um e-mail quando o preço atinge o valor definido pelo usuário.

Você cadastra um alerta com o par (`BTCUSDT`), o preço-limite e a direção: `UP` para avisar quando subir até o valor, `DOWN` para quando cair.

## Como funciona

O usuário cadastra os alertas pela API. A aplicação mantém uma conexão WebSocket com a Binance e recebe o preço de cada moeda com alerta ativo assim que ele muda. A cada segundo, um ciclo avalia os alertas com o último preço recebido (se a conexão cair, o preço é buscado via REST até ela voltar):

![Fluxo do Crypto Price Alert](docs/fluxo_cripto_price.png)

Cada alerta dispara uma vez só: depois do e-mail ele é desativado e pode ser reativado pela API.

## Stack

Java 21 · Spring Boot 3.5 · PostgreSQL 16 · Redis 7 · Spring Mail · Micrometer · JUnit 5 · Docker Compose

## API

| Método | Rota | Descrição |
|---|---|---|
| `POST` | `/alerts` | cria um alerta |
| `GET` | `/alerts` | lista os alertas |
| `GET` | `/alerts/{id}` | busca um alerta |
| `PUT` | `/alerts/{id}` | atualiza um alerta |
| `PATCH` | `/alerts/{id}` | ativa ou desativa |
| `DELETE` | `/alerts/{id}` | remove |

```json
POST /alerts
{
  "email": "voce@email.com",
  "symbol": "BTCUSDT",
  "priceLimit": 95000.00,
  "alertType": "UP"
}
```

## Rodando localmente

Precisa de Java 21 e Docker.

```bash
git clone https://github.com/Deivid021/crypto-price-alert.git
cd crypto-price-alert

cp .env.example .env
docker compose up -d

cp src/main/resources/application.properties.example src/main/resources/application.properties
# preencha o usuário e a senha de app do Gmail

./mvnw spring-boot:run
```

A API sobe em `http://localhost:8080`.

## Testes e desempenho

```bash
./mvnw test
```

Para medir o tempo do ciclo com uma carga controlada:

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=benchmark
scripts/benchmark.sh baseline 300 5
```

Os relatórios ficam em `docs/benchmark/`.
