# ADR 002: Uma thread virtual por requisição HTTP

- **Status:** Aceito (registro retroativo)
- **Versão de referência:** 3.0.1 (a seção 5 descreve a correção feita nessa versão)
- **Relacionada:** [ADR 001](0001-websockets-rfc6455-nio-virtual-threads.md)

---

## 1. Contexto

O Bedrock atende HTTP com o `com.sun.net.httpserver.HttpServer` do próprio JDK. Ao receber uma conexão, esse
servidor entrega o trabalho a um `Executor`. A escolha desse executor decide quantas requisições podem esperar
ao mesmo tempo, e quanto custa cada espera.

Um handler típico do Bedrock espera: uma consulta no banco (`BedrockJdbc`), uma chamada a outro serviço, ou
uma leitura de disco. Nessas esperas, a thread não faz trabalho útil.

## 2. Decisão

O executor é `Executors.newVirtualThreadPerTaskExecutor()`, em `BedrockApp.start()`
(`bedrock-core/.../core/BedrockApp.java`, método `start()`). Cada requisição ganha uma thread virtual própria. O código do
handler é síncrono e bloqueante, como em qualquer servidor de threads por requisição.

Não há pool de tamanho fixo, e não há configuração para trocar o executor.

## 3. Consequências

**Positivas**

- O código do handler é linear: `jdbc.query(...)` bloqueia, e o resultado vem na linha seguinte. Não há
  callbacks nem `CompletableFuture` no caminho do usuário.
- O número de requisições em espera não é limitado por um pool. Esperar custa a memória da pilha da thread
  virtual, que cresce sob demanda.

**Negativas**

- Não há limite de concorrência. Uma rajada de requisições lentas pode abrir muitas conexões com o banco, e o
  limite passa a ser o do próprio `BedrockJdbc.pooled(...)`, quando usado, ou o do banco.
- Threads virtuais não são um substituto para pool de conexões. Um pool de 10 conexões continua limitando as
  consultas em andamento a 10, e as threads extras ficam esperando.

## 4. Evidência

Benchmark JMH em `benchmarks/`, com 500 requisições simultâneas e handler que espera 50 ms:

| Servidor | Latência do lote (média ± erro) |
|----------|--------------------------------|
| `HttpServer` + threads virtuais | 97 ± 10 ms |
| `HttpServer` + pool fixo de 200 threads de plataforma | 158 ± 6 ms |
| `BedrockApp` (com backlog 1024, após a correção) | 95 ± 4 ms |

Os três usam backlog 1024. Antes da correção, o `BedrockApp` usava backlog 0 e levava 1418 ± 1515 ms, o que
mostrava o problema da seção 5, e não o executor. Medição de memória com 500 requisições em espera: 26 threads de plataforma com threads
virtuais, e 225 com o pool de 200 (ver o README de `benchmarks/`).

## 5. Fila de aceitação (backlog)

`BedrockApp.start()` criava o servidor com `HttpServer.create(endereço, 0)`. Com backlog 0, o JDK usa um valor
pequeno, e uma rajada de conexões simultâneas estoura a fila do TCP. As conexões que sobram esperam a
retransmissão, e a latência sobe para múltiplos de 1 s. Medido antes da correção: o lote de 500 requisições levou
1,1 a 2,1 s no `BedrockApp`.

Isso não era um problema do executor. Era da configuração do servidor. A correção: `DEFAULT_ACCEPT_BACKLOG = 1024`,
com `app.acceptBacklog(n)` para trocar o valor antes de `start()`. Teste de regressão:
`AcceptBacklogTest.burstOf500ConnectionsDoesNotStallOnTcpRetransmission`. Com o backlog 0 de volta, esse teste
falha (2820 ms). Com 1024, o lote leva cerca de 95 ms.

## 6. Alternativas consideradas

- **Pool fixo de threads de plataforma** (o padrão de muitos servidores tradicionais). Limita a concorrência
  ao tamanho do pool, e cada thread custa uma pilha reservada. Medido: mais lento no lote de 500, e 225 threads
  de plataforma contra 26.
- **Programação reativa** (Netty, `CompletableFuture` em cadeia). Dá a mesma concorrência com um custo de
  complexidade maior no código do usuário, o que contraria o objetivo educacional do projeto.
