# Crypto Price Alert

Sistema de monitoramento de criptomoedas com disparo de alertas por e-mail. Você cadastra um alerta com o símbolo, preço-limite e direção (subiu até X ou caiu até X), e o sistema avisa quando a condição for atingida.

## Como funciona

1. Você cria um alerta via API REST informando símbolo, preço-limite, tipo (`UP` ou `DOWN`) e e-mail
2. A cada 10 segundos, o sistema consulta o preço atual na Binance
3. Quando o preço atinge o limite, um e-mail é enviado e o alerta é desativado automaticamente
4. Todo preço consultado é salvo no PostgreSQL (histórico) e cacheado no Redis (último preço + timestamp)

## Stack

- **Java 21** + **Spring Boot 3.5**
- **PostgreSQL 16** — persistência de alertas e histórico de preços
- **Redis 7** — cache do último preço por símbolo
- **Spring Mail** — notificações via SMTP do Gmail
- **Binance API** — cotações em tempo real (`/api/v3/ticker/price`)
- **Docker Compose** — sobe Postgres e Redis localmente

## Endpoints

| Método | Rota | Descrição |
|--------|------|-----------|
| `POST` | `/alerts` | Cria um novo alerta |
| `GET` | `/alerts` | Lista todos os alertas |
| `GET` | `/alerts/{id}` | Busca alerta por ID |
| `PUT` | `/alerts/{id}` | Atualiza um alerta |
| `PATCH` | `/alerts/{id}` | Ativa ou desativa um alerta |
| `DELETE` | `/alerts/{id}` | Remove um alerta |

### Exemplo de criação de alerta

```json
POST /alerts
{
  "email": "voce@email.com",
  "symbol": "BTCUSDT",
  "priceLimit": 95000.00,
  "alertType": "UP"
}
```

## Como rodar

**Pré-requisitos:** Java 21, Maven, Docker

```bash
# Clone o repositório
git clone https://github.com/Deivid021/crypto-price-alert.git
cd crypto-price-alert

# Suba o banco e o cache
docker-compose up -d

# Configure as variáveis de ambiente (veja o .example)
cp src/main/resources/application.properties.example src/main/resources/application.properties
# edite o arquivo com suas credenciais SMTP e configurações do banco

# Rode a aplicação
./mvnw spring-boot:run
```

A API estará disponível em `http://localhost:8080`.

## Configuração

Copie o `application.properties.example` e preencha:

```properties
# Banco de dados
spring.datasource.url=jdbc:postgresql://localhost:5432/crypto_alert
spring.datasource.username=seu_usuario
spring.datasource.password=sua_senha

# Redis
spring.data.redis.host=localhost
spring.data.redis.port=6379

# E-mail (Gmail)
spring.mail.username=seu_email@gmail.com
spring.mail.password=sua_senha_de_app
```

> As credenciais reais ficam fora do controle de versão. Nunca suba o `application.properties` com dados reais.

## Roadmap

- [ ] Refatorar tarefa de monitoramento seguindo responsabilidade única (SOLID)
- [ ] Substituir polling REST por WebSocket com a Binance para cotações em tempo real
- [ ] Adicionar notificação via Telegram
- [ ] Desacoplar detecção de alerta do envio de notificação com mensageria (fila)
- [ ] Autenticação para suporte multiusuário