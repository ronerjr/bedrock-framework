# ADR 003: IoC com detecção de ciclo por DFS

- **Status:** Aceito (registro retroativo)
- **Versão de referência:** 3.0.0

---

## 1. Contexto

O Bedrock precisa criar objetos na ordem certa: um `LinkService` depende de um `LinkRepository`, que depende de um
`BedrockJdbc`. Quem monta essa ordem é o `BedrockContainer`.

Um ciclo (`A` precisa de `B`, e `B` precisa de `A`) não tem ordem válida. Sem detecção, a resolução recursiva
estoura a pilha com `StackOverflowError`, uma exceção que não diz qual classe causou o problema.

## 2. Decisão

A resolução é uma busca em profundidade (DFS) pelo grafo de construtores. O estado da busca é um conjunto,
`resolving`, com as classes que estão no caminho atual da recursão (`BedrockContainer.java`, linhas 96 a 198):

1. Ao entrar numa classe, verifica se ela já está em `resolving`. Se estiver, há um ciclo, e o contêiner lança
   `BedrockException` com o nome da classe.
2. Adiciona a classe a `resolving` e resolve os parâmetros do construtor, recursivamente.
3. Depois de criar o objeto, remove a classe de `resolving`. O `remove` fica no corpo do `try`, e não num
   `finally`. Se a resolução lança exceção, a classe pode continuar no conjunto. Como essa exceção interrompe o
   registro, isso não aparece para quem usa o framework normalmente, mas um `finally` deixaria o invariante
   explícito.

Por ser o caminho atual da recursão, o conjunto registra só as classes que estão sendo resolvidas agora. Uma classe
que já foi criada e é pedida de novo, por outro caminho, não é um ciclo. O contêiner a reaproveita.

## 3. Consequências

**Positivas**

- O erro diz qual classe entrou no ciclo. Um `StackOverflowError` diria só a pilha.
- O código cabe em uma função, e o leitor consegue seguir a recursão inteira. Isso é o que o tutorial do
  Módulo 03 usa para explicar a injeção.
- Sem dependências: a detecção é um `Set` do JDK.

**Negativas**

- O erro aponta a classe que fechou o ciclo, e não necessariamente a que deveria ser redesenhada. O texto da ação
  sugere revisar os construtores, mas não diz qual.
- A ordem em que as classes são resolvidas depende da ordem dos construtores retornados pela reflexão. Um ciclo
  sempre é detectado, mas a classe citada na mensagem pode variar com a ordem de registro.

## 4. Alternativas consideradas

- **Coloração de três cores** (branco, cinza, preto) em um grafo montado antes da criação. Dá o mesmo resultado,
  mas exige montar o grafo como estrutura separada. Para o tamanho do contêiner, isso acrescenta código sem
  ganho.
- **Limite de profundidade** sem detecção explícita. Detectaria o problema tarde e com uma mensagem genérica.
- **Permitir ciclos com proxies**, como o Spring faz por padrão nas versões anteriores ao 2.6. Exige proxies em
  tempo de execução, e o Bedrock não tem proxies (ver a comparação no Módulo 03).
