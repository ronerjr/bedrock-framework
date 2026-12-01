# ADR 004: Zero dependências de runtime e parser JSON próprio

- **Status:** Aceito (registro retroativo, reafirmado na 3.0)
- **Versão de referência:** 3.0.0

---

## 1. Contexto

O Bedrock é um framework educacional. O objetivo declarado no README é que quem o lê consiga entender o que
acontece em cada etapa de uma requisição. Uma dependência de runtime tira esse controle de quem lê: o código
que importa o JSON, por exemplo, não está no repositório.

## 2. Decisão

O `bedrock-core` não tem dependências de runtime. As únicas dependências declaradas são de teste (JUnit e Mockito,
com `<scope>test</scope>`).

O JSON é lido e escrito por código do próprio projeto: `BedrockJson` (leitor recursivo, `JsonReader`) e o
serializador de records, POJOs, mapas e coleções. Não há Jackson, Gson nem outra biblioteca no caminho.

## 3. Consequências

**Positivas**

- Qualquer linha do caminho de uma requisição pode ser lida no repositório. O Módulo 02 do tutorial percorre o
  parser inteiro.
- O projeto não tem conflito de versão com as bibliotecas do usuário, e o `pom.xml` do usuário fica com uma
  dependência só.
- A superfície de ataque é o código deste repositório, que tem testes de borda (`BedrockJsonEdgeCasesTest`,
  27 casos). Ele não depende de uma biblioteca que precise de atualização de segurança separada.

**Negativas**

- Um parser próprio tem casos que uma biblioteca madura já tratou. O Módulo 02 mostra alguns: números grandes
  viram `Double` sem aviso, e surrogates isolados passam sem erro.
- O Bedrock não tem os formatos e as anotações do Jackson (datas, polimorfismo, nomes customizados). Quem precisa
  disso não pode usar o framework como está.
- O desempenho do parser não foi comparado com o Jackson. Não há benchmark no repositório para essa parte.

## 4. Limites da decisão

A regra é "zero dependências de runtime", e ela vale para o `bedrock-core`. O módulo `benchmarks/` depende de JMH,
e não é publicado com o framework. O tutorial (`app/`) usa o SQLite JDBC driver. Essas escolhas ficam fora do
núcleo.

## 5. Alternativas consideradas

- **Jackson.** Maduro e rápido. Foi descartado porque tira o parser do caminho que o projeto quer ensinar. O
  Módulo 02 do tutorial faz a comparação.
- **Parser próprio com um gerador (ANTLR, JavaCC).** Adiciona uma etapa de build e um código gerado, que também
  sai do alcance de quem lê.
