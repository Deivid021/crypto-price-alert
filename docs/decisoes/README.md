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

---

## Etapa 4 — WebSocket

**O que:** o preço deixou de ser buscado pelo ciclo e passou a ser **empurrado** pela Binance.
A aplicação mantém uma conexão WebSocket assinando o stream `@miniTicker` de cada símbolo com
alerta ativo. Cada preço recebido vai para um armazenamento em memória (`LatestPriceStore`).
O ciclo passou de 10 s para 1 s e lê o último preço da memória, sem rede. O REST da etapa 3
virou reserva: só é usado quando não há preço do WebSocket.

```
Coleta        BinancePriceStream  ── WebSocket, recebe preços o tempo todo ──►  LatestPriceStore
Processamento BinanceTask (1 s)   ── PriceFeedService: WebSocket ou REST ──►  AlertTriggerService
Distribuição  AlertNotificationService ── e-mail
```

**Resultado** (mesma máquina, rede e carga das etapas anteriores: 10 símbolos × 5 alertas, 5 min):

| | Baseline | Concorrência | WebSocket |
|---|---|---|---|
| Intervalo entre ciclos | 10 s | 10 s | 1 s |
| Duração média do ciclo | 3.652 ms | 587 ms | **56,5 ms** (p50 11,9 ms) |
| Requisições REST à Binance em 5 min | 300 | 300 | 44 |
| Latência de detecção média (preço muda → alerta avaliado) | ~8.650 ms (estimada) | ~5.590 ms (estimada) | **961 ms (medida)** |

- *Latência de detecção* é o número que importa para quem recebe o alerta. Com polling ela é
  estimada: em média o preço muda na metade do intervalo (5 s) + a duração do ciclo. Com WebSocket
  ela é **medida**: horário do evento na Binance (campo `E` da mensagem) até o ciclo usar o preço
  (`crypto.price.lag`, média 904 ms, p95 1.133 ms) + duração do ciclo. Depende do relógio estar
  sincronizado (NTP; nesta máquina, erro de ~1 ms).
- Contra o baseline: ciclo **−98,5%**, latência de detecção **−88,9%**.
- O p95 do ciclo (319 ms) são os ciclos que caíram no REST de reserva (ver limites).

Relatórios: `docs/benchmark/websocket-20261209-2147.md` e, da primeira tentativa,
`docs/benchmark/websocket-v1-idade-por-simbolo-20261209-2138.md`.

**O erro da primeira versão (e o que ele ensinou)**

Na primeira versão, um preço valia por até 5 s depois de chegar. O benchmark mostrou 21% das
cotações caindo no REST. Motivo: a Binance só manda mensagem quando o preço **muda**; moedas pouco
negociadas ficam vários segundos sem mensagem. Ficar sem mensagem não significa "preço velho",
significa "não mudou". A validade passou a ser **da conexão**, não do preço:
- enquanto a conexão está viva, o último preço recebido é o preço atual;
- se a conexão cai, todos os preços são descartados e o REST assume até reconectar;
- ao cancelar a assinatura de um símbolo, o preço dele é descartado.

Resultado: de 21% para 1,5% das cotações no REST.

**Decisões**
- *Cliente WebSocket do próprio Java* (`java.net.http`), sem dependência nova. Ele já responde os
  pings da Binance com pong.
- *Uma conexão para todos os símbolos*, com `SUBSCRIBE`/`UNSUBSCRIBE` só da diferença a cada ciclo.
  Todos os símbolos vão numa mensagem só: a Binance limita a 5 mensagens por segundo por conexão.
- *Reconexão com backoff exponencial* (1 s, 2 s, 4 s… até 60 s) e reassinatura automática.
  Não martela a Binance enquanto ela está fora.
- *Detecção de conexão zumbi.* O TCP pode continuar "aberto" sem chegar nada. A Binance manda ping
  a cada ~20 s; se passar 60 s sem mensagem nem ping, a conexão é derrubada e refeita.
- *Último preço em memória, não no Redis.* É escrito a cada mensagem e lido a cada ciclo; no Redis
  seriam idas e voltas de rede nas duas pontas. `ConcurrentHashMap` porque quem escreve (thread do
  WebSocket) não é quem lê (thread do ciclo).
- *Ciclo continua existindo* (em vez de avaliar os alertas a cada mensagem). O ciclo lê os alertas
  ativos do banco uma vez por segundo; avaliar a cada mensagem exigiria manter os alertas em memória
  e invalidar quando a API muda algum. 1 s de espera máxima é um bom preço pela simplicidade.
- *Histórico no Postgres continua a cada 10 s por símbolo.* Gravar a cada ciclo de 1 s multiplicaria
  a tabela por 10 sem ganho. O Redis (último preço) é atualizado a cada ciclo.
- *Relógio injetável* (`Clock`): os testes controlam o tempo em vez de depender de `sleep`.

**Testes**
- `BinancePriceStreamTest`: um WebSocket falso anota o que foi enviado, e o teste faz o papel da
  Binance chamando o listener. Cobre assinatura só da diferença, mensagem em pedaços, reconexão
  quando cai, nova tentativa quando não conecta, conexão zumbi, ping mantendo a conexão viva e
  descarte dos preços ao cair.
- `BinanceTaskTest`: preço do WebSocket usado sem nenhuma requisição REST; REST quando não há
  preço; mistura dos dois no mesmo ciclo; histórico espaçado com ciclo de 1 s.
- Validado com mutações: desligar o descarte ao cair, o vigia de conexão zumbi, o ping como
  atividade, a assinatura só da diferença ou o uso do WebSocket faz algum teste falhar.

**Limites conhecidos**
- Símbolo recém-assinado e pouco negociado fica no REST até a primeira mensagem chegar (no
  benchmark, quase todas as 44 requisições REST foram do DOTUSDT). Melhoria possível: guardar o
  preço do REST no store quando a conexão está viva e o símbolo já foi assinado.
- Símbolo inexistente (ex.: `XXXUSDT`) nunca recebe mensagem, então vai ao REST todo ciclo
  (1 por segundo) e falha. O certo é validar o símbolo ao criar o alerta.
- Cada instância da aplicação abre sua própria conexão. Tudo bem para a coleta; o problema de
  várias instâncias é o **processamento** (e-mail duplicado), que é a próxima etapa.

**Perguntas prováveis**
- *Por que WebSocket?* Com polling a cada 10 s, o preço podia mudar e o alerta só ser avaliado
  até 10 s depois, e cada ciclo custava 10 requisições. Com WebSocket a Binance avisa quando muda:
  a detecção caiu de ~8,6 s para ~1 s em média, e as requisições de 300 para 44 em 5 min.
- *E se o WebSocket cair?* Os preços em memória são descartados, o ciclo cai no REST em paralelo
  (etapa 3) e a conexão é refeita com backoff. O alerta continua funcionando, só mais devagar.
- *Como sabe que a conexão está viva se a moeda não mudou de preço?* Pelos pings da Binance a cada
  ~20 s. 60 s sem nada é conexão zumbi.
- *Por que não avaliar o alerta direto quando a mensagem chega?* Daria para ganhar até 1 s, mas
  exigiria manter os alertas em memória e sincronizar com a API. O ciclo de 1 s é mais simples e o
  ganho seria pequeno perto do ~1 s que o preço já leva para chegar.
- *Como mediu a latência?* A Binance manda o horário do evento em cada mensagem. A diferença até o
  ciclo usar o preço é registrada num `Timer` do Micrometer, só na primeira vez que cada preço é usado.

---

## Etapa 5 — Várias instâncias sem e-mail duplicado

**O problema:** escalar horizontalmente significa rodar várias cópias da aplicação atrás de um
balanceador. Cada cópia tem seu próprio agendador e lê os mesmos alertas do mesmo banco: todas
veriam o preço bater e todas mandariam o e-mail. Não tem relação com as virtual threads da etapa 3,
que trabalham *dentro* de uma instância (e lá o processamento já era sequencial).

**O que:** eleição de líder com **lease no Redis**. Só a instância líder processa os alertas e mantém
o WebSocket aberto; as outras pulam o ciclo e ficam de reserva. A API REST atende em todas, porque não
tem estado.

```
Instância A ── SET lider "A" NX PX 15000 ──►  Redis  ◄── mesma tentativa ── Instância B
   (conseguiu: é a líder, renova a cada 1 s)            (chave tem outro dono: pula o ciclo)
```

- A chave `crypto-price-alert:leader` guarda o id da líder e **expira sozinha** em 15 s.
- A líder renova o prazo a cada ciclo (1 s). Se ela morrer, para de renovar, a chave expira e outra
  instância assume.
- Ao desligar normalmente, a líder apaga a chave e outra assume no ciclo seguinte.

**Resultado** (`scripts/teste-multi-instancia.sh`, relatório `docs/benchmark/multi-instancia-20261210-2047.md`):
duas instâncias reais, mesmo Postgres e Redis, e-mails capturados pelo Mailpit (SMTP falso).

| Cenário | E-mails esperados | Recebidos | Troca de líder |
|---|---|---|---|
| Duas instâncias no ar, alertas criados pelas duas | 6 | 6, nenhum duplicado | — |
| Líder morta com `kill -9` (queda brusca) | +3 | 9, nenhum duplicado | ~15 s (prazo do lease) |
| Líder desligada normalmente | +3 | 12, nenhum duplicado | ~1,9 s |

**Decisões**
- *Lease (liderança com prazo) em vez de lock por ciclo.* Com ciclo de 1 s, um lock por ciclo faria as
  instâncias disputarem o Redis toda hora e a liderança trocaria de mão sem motivo. Com lease, uma
  instância fica líder de forma estável, e só a líder precisa manter o WebSocket.
- *Scripts Lua para "ler o dono e decidir".* "Se o dono for eu, renova" são dois comandos; entre eles
  o lease poderia expirar e outra instância assumir, e eu renovaria o lease DELA. O Redis roda um
  script Lua inteiro sem intercalar outros clientes: ler + decidir + gravar fica atômico. O mesmo
  vale para liberar: só apaga se o dono ainda for eu.
- *Id da instância = host + pid + sufixo aleatório.* Único mesmo com várias cópias na mesma máquina,
  e legível nos logs.
- *Conferir a liderança antes de cada símbolo, não só no início do ciclo.* Processar tem efeito
  colateral (e-mail). Se um ciclo demorar mais que o prazo (REST ou SMTP lentos), outra instância
  pode ter assumido no meio; aí a antiga para antes do próximo símbolo.
- *Redis fora do ar = ninguém é líder.* Sem coordenação não dá para garantir exclusividade.
  Escolha consciente: **prefiro atrasar alertas a mandar e-mail duplicado**.
- *Quem perde a liderança fecha o WebSocket* e descarta os preços em memória. Só a líder coleta.
- *Implementação própria (~60 linhas) em vez de biblioteca.* Em produção eu usaria o ShedLock (com
  Redis ou JDBC), que já trata esses casos. Aqui o objetivo era entender e conseguir explicar cada
  linha.
- *Mailpit no docker compose* (perfil `mail`, opcional): SMTP falso para testar sem mandar e-mail real.

**O bug que o teste real pegou**

Na primeira execução, o desligamento normal demorou 15 s para trocar de líder, igual a uma queda
brusca. O log mostrou: "LettuceConnectionFactory has been STOPPED". No desligamento, o Spring **para
os componentes com ciclo de vida primeiro** (entre eles a conexão com o Redis) e **só depois chama os
`@PreDestroy`**. O `liberar()` rodava com o Redis já desconectado. Correção: liberar no
`ContextClosedEvent`, o primeiro passo do desligamento, e marcar "encerrando" para que um último ciclo
do agendador não pegue a liderança de volta (os dois métodos são `synchronized`). Os testes unitários
não pegariam isso: só aparece com o Spring de verdade desligando.

**Testes**
- `RedisLeaderLeaseTest`, contra o **Redis real** (expiração e atomicidade são do Redis; um mock não
  reproduziria): só uma líder, renovação, outra assume quando expira, liberar passa a vez, liberar
  nunca apaga o lease de outra, desligando não retoma, Redis fora do ar não lidera.
- `BinanceTaskTest`: não líder pula o ciclo inteiro; quem perde a liderança fecha o WebSocket; perder a
  liderança no meio do ciclo para antes do próximo símbolo.
- `BinancePriceStreamTest`: pausar fecha e não reconecta; voltar a acompanhar conecta de novo.
- Validado com mutações: gravar sem checar o dono, liberar sem checar o dono, tirar a checagem no meio
  do ciclo ou não fechar o WebSocket faz algum teste falhar.

**Limites conhecidos**
- *Pausa longa da líder.* Se a líder travar mais de 15 s (pausa de GC enorme, máquina congelada) no
  meio do envio de um e-mail, outra assume enquanto a antiga ainda acha que é líder: um e-mail pode
  duplicar nesse caso extremo. A solução completa é tornar o disparo idempotente: marcar o alerta como
  notificado de forma atômica (`UPDATE ... SET active = false WHERE id = ? AND active = true`, ou
  `SETNX` no Redis) antes de mandar.
- *Queda brusca = até 15 s sem processar.* Prazo menor troca mais rápido, mas aumenta o risco acima.
- *Só uma instância processa.* A escala horizontal aqui é de disponibilidade e da API, não de
  processamento. Para dividir o processamento entre instâncias seria preciso particionar os símbolos
  (cada instância cuida de uma parte), o que só compensa com muito mais volume.

**Perguntas prováveis**
- *Como você evita e-mail duplicado com várias instâncias?* Eleição de líder com lease no Redis: a
  chave guarda o id da líder e expira em 15 s; a líder renova a cada ciclo; só ela processa. Testado
  com duas instâncias reais: nenhum e-mail duplicado.
- *E se a líder morrer?* Ela para de renovar, o lease expira em até 15 s e outra assume sozinha.
  Desligando normalmente, ela libera na hora e a troca leva ~2 s.
- *Por que Lua?* Para "ler o dono e renovar/apagar só se for meu" ser atômico. Em dois comandos
  separados, eu poderia renovar ou apagar o lease de outra instância.
- *Isso é 100% garantido?* Não: lease com prazo tem o caso da pausa longa. O complemento é o disparo
  idempotente (marcar o alerta como notificado atomicamente antes de mandar). Saber o limite é parte
  da resposta.
- *Por que não ShedLock?* Em produção usaria. Aqui fiz na mão para entender o mecanismo.
