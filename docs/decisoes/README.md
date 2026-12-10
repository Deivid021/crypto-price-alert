# Decisões técnicas

Registro do que foi feito em cada etapa da evolução do projeto e, principalmente, **por quê**.
Cada seção termina com as perguntas que alguém pode fazer sobre ela, e as respostas.

---

## Etapa 0 — Baseline de performance

**O que:** timers do Micrometer (`crypto.cycle.duration` e `crypto.binance.fetch` por símbolo),
um perfil `benchmark` que expõe `/actuator/metrics` e o script `scripts/benchmark.sh`.
Resultado em `docs/benchmark/baseline-20261207-2150.md`.

**Por quê:** sem medir o "antes", nenhuma melhoria pode ser provada depois.
A medição foi feita ANTES de qualquer mudança de código.

**Achado principal:** 97% do tempo do ciclo (3.546 de 3.652 ms) é espera de rede,
porque as requisições à Binance são feitas uma de cada vez. Postgres, Redis e a avaliação
dos alertas somam só ~106 ms.

**Perguntas prováveis**
- *Como você mediu?* Timers do Micrometer. A média é exata: diferença de tempo total ÷ diferença
  de contagem entre duas leituras das métricas. Percentis vêm de uma janela móvel (aproximados).
- *Por que alertas que nunca disparam?* Carga idêntica no antes e no depois, sem depender do
  preço do mercado e sem mandar e-mail.
- *Latência vs. tempo de processamento?* São coisas diferentes. Tempo de processamento = quanto
  dura um ciclo. Latência de detecção = quanto tempo entre o preço mudar e o sistema perceber;
  com polling de 10 s, isso é ~5 s em média, independente de quão rápido o ciclo é.

---

## Etapa 1 — Testes de caracterização

**O que:** `BinanceTaskTest`, 12 testes que registram o comportamento ATUAL do ciclo.

**Por quê:** são a rede de segurança da refatoração. Se um teste quebrar durante a refatoração,
mudamos comportamento sem querer.

**Decisões**
- Defeitos conhecidos foram testados como "COMPORTAMENTO ATUAL" em vez de corrigidos:
  refatorar e mudar comportamento no mesmo passo torna impossível saber o que quebrou o quê.
- `MockRestServiceServer` em vez de mockar o `RestTemplate`: ele intercepta a requisição HTTP,
  então também testa a URL montada e a conversão do JSON para `BinanceDTO`.
- `PriceAlertService` real (não mock): é a regra que queremos proteger; mockar esconderia ela.
- Validação dos testes: trocar `>=` por `>` na regra fez o `precoIgualAoLimite` falhar.
  Teste que nunca falha não protege nada.

**Defeitos registrados (serão corrigidos de propósito em etapas futuras)**
1. Erro da Binance em um símbolo interrompe o ciclo. Como a ordem dos símbolos é sempre a mesma,
   um símbolo inválido cadastrado por um usuário bloqueia para sempre os alertas dos símbolos
   seguintes, de outros usuários.
2. Falha no e-mail interrompe o ciclo e o alerta continua ativo: tenta de novo a cada ciclo.
3. O e-mail diz "bateu o preço definido de X", mas X é o preço atual, não o limite.

**Perguntas prováveis**
- *Se eu apagar `alert.setActive(false)`, o que quebra?* Os testes que conferem
  `isActive()).isFalse()` após um disparo. O `verify(...).save(alert)` continuaria passando,
  porque o save ainda acontece — por isso o teste confere o ESTADO, não só a chamada.
- *Como o teste prova uma requisição só por símbolo?* `expect(once(), ...)` no servidor falso:
  uma segunda requisição faz o servidor lançar erro; nenhuma faz o `binance.verify()` falhar.

---

## Etapa 2 — Refatoração SOLID (Responsabilidade Única)

**O que:** o `BinanceTask` fazia tudo. Foi dividido pelo critério "um motivo para mudar":

| Classe | Faz | Motivo para mudar |
|---|---|---|
| `client/BinancePriceClient` | busca a cotação de um símbolo | trocar REST por WebSocket |
| `service/AlertTriggerService` | decide quais alertas dispararam, notifica e desativa | regra de disparo / pós-disparo |
| `service/AlertNotificationService` | monta a mensagem e envia | novo canal (Telegram) ou novo texto |
| `service/PriceHistoryService` | grava histórico (Postgres) e último preço (Redis) | onde/quando guardar preços |
| `service/BinanceTask` | só orquestra a ordem: buscar → avaliar → registrar | agendamento ou sequência do ciclo |

Apoio:
- `dto/PriceQuote` (record): o contrato entre quem coleta e quem processa. Quando vier o
  WebSocket, ele produz o mesmo `PriceQuote` e o resto do sistema não muda.
- `config/HttpClientConfig`: o `RestTemplate` virou bean injetável (antes era `new` dentro da
  classe). Pode ser trocado em teste e configurado num lugar só.
- O remetente do e-mail passou de `@Value` em campo para parâmetro do construtor do
  `AlertNotificationService`: dependência explícita, sem reflection no teste.

**Como provamos que nada mudou:** os 12 testes de caracterização continuaram verdes com as
asserções intactas. Só o `setUp` mudou (a forma de montar os objetos).
Os testes montam as classes reais e mockam só as bordas (banco, e-mail, cache, HTTP) —
por isso continuam testando o comportamento do ciclo, não a estrutura interna.

**Perguntas prováveis**
- *O que é Responsabilidade Única?* Uma classe deve ter um único motivo para mudar.
  "Fazer uma coisa só" é a versão simplificada; "motivo para mudar" é o critério prático.
- *Por que o `BinanceTask` ficou tão pequeno?* Ele virou orquestrador: sabe a ORDEM dos passos,
  não COMO cada passo é feito.
- *O que isso facilita?* WebSocket muda só o client; Telegram muda só a notificação;
  concorrência muda só o laço do orquestrador. E cada parte pode ser testada isolada.
- *Por que o comportamento ruim (e-mail com texto errado, ciclo que para no erro) foi mantido?*
  Porque refatoração não muda comportamento. As correções vêm em commits próprios, com o teste
  correspondente mudando junto — fica explícito no histórico o que mudou e por quê.

---

## Etapa 3 — Concorrência

**O que:** as consultas à Binance passaram a ser disparadas todas ao mesmo tempo, em virtual
threads (Java 21). Os resultados são processados depois, um de cada vez, na ordem original.

**Resultado** (mesma máquina, rede e carga do baseline: 10 símbolos × 5 alertas, 5 min):

| | Baseline (sequencial) | Concorrência | Diferença |
|---|---|---|---|
| Duração média do ciclo | 3.652 ms | 587 ms | **−83,9%** |
| p95 do ciclo | 5.096 ms | 1.204 ms | −76,4% |
| Média por requisição à Binance | 355 ms | 366 ms | ~igual |
| Sobreposição das requisições | 0,97× | 6,24× | |

A média por requisição ficou praticamente igual: a rede não ficou mais rápida, as requisições
só pararam de esperar umas pelas outras. Isso mostra que a comparação é justa.
Relatórios: `docs/benchmark/baseline-20261207-2150.md` e `docs/benchmark/concorrencia-20261209-2015.md`.

**Decisões**
- *Paralelizar só a busca, não o processamento.* 97% do ciclo era rede; avaliar alertas, mandar
  e-mail e gravar continua sequencial e na ordem original. Mais simples, previsível e sem
  disputa entre threads pelos mesmos alertas.
- *Virtual threads em vez de pool de threads.* Cada consulta passa quase todo o tempo esperando
  a rede (I/O). Virtual threads são baratas para isso: uma por requisição, sem dimensionar pool.
- *`CompletableFuture.supplyAsync` + `join()` na ordem original.* Todas começam juntas; o `join`
  só espera o que ainda não terminou.
- *Correção do defeito 1 (mudança de comportamento proposital).* Com consultas em paralelo,
  um símbolo com erro não derruba mais o ciclo: é logado, contado em
  `crypto.binance.fetch.errors` e os outros seguem. O teste antigo ("erro interrompe o ciclo")
  foi substituído por "erro em um símbolo é isolado".
- *Timeouts no `RestTemplate`* (2 s para conectar, 5 s para ler). Antes não havia nenhum:
  uma requisição travada seguraria o ciclo para sempre.

**Como o teste prova o paralelismo:** um cliente falso em que cada consulta só termina quando
as duas já começaram (`CountDownLatch`). Em sequência, a primeira esperaria a segunda, que nunca
começaria. Validado: com o código propositalmente sequencial, o teste falha.

**Limites conhecidos**
- Paralelismo sem teto: com centenas de símbolos, seriam centenas de requisições simultâneas,
  arriscando o limite de requisições da Binance. Solução se precisar: limitar com `Semaphore`.
- A Binance tem um endpoint que devolve vários símbolos numa requisição só
  (`/ticker/price?symbols=[...]`). Para REST seria até mais simples. Não foi usado porque o
  próximo passo é trocar o REST por WebSocket, que resolve a coleta de outro jeito.
- Falha no envio de e-mail (defeito 2) continua interrompendo o ciclo. Fica para outra etapa.

**Perguntas prováveis**
- *O que mudou e quanto ganhou?* Consultas em paralelo; o ciclo caiu de 3,65 s para 0,59 s
  em média (−83,9%), medido antes e depois com a mesma carga.
- *Por que não paralelizou tudo?* Porque o gargalo era só a rede; paralelizar a escrita traria
  risco de concorrência sem ganho relevante.
- *O que são virtual threads?* Threads leves gerenciadas pela JVM; quando uma bloqueia em I/O,
  a JVM libera a thread do sistema operacional para outra. Ideais para muitas tarefas que
  passam o tempo esperando.
- *E se a Binance cair para um símbolo?* Ele é ignorado naquele ciclo, logado e contado;
  os outros são processados normalmente.
