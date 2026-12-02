# Bedrock Benchmarks (JMH)

Benchmarks for the thread model behind Bedrock's HTTP server. The question they answer:

> When a handler spends most of its time waiting (a database, another service), how much does the choice of
> executor matter for latency and memory?

Three servers are compared. They differ only in the executor that runs each request:

| Name | Server | Executor |
|------|--------|----------|
| `bedrock` | `BedrockApp`, as shipped in 3.0.1 | Virtual thread per request (hard-coded) |
| `virtual` | JDK `HttpServer` | `Executors.newVirtualThreadPerTaskExecutor()` |
| `platform200` | JDK `HttpServer` | `Executors.newFixedThreadPool(200)`, platform threads |

The handler sleeps 50 ms to simulate I/O. Each benchmark operation sends 500 requests at once and waits for all
of them. The client is the JDK `HttpClient` with HTTP/1.1, running on virtual threads, in the same JVM.

## Environment (where the numbers below were measured)

- AMD Ryzen 7 5825U, 16 logical cores, 30 GiB RAM, Linux 7.0
- OpenJDK 21.0.6
- JMH 1.37, bedrock-core 3.0.1 from Maven Central

Results depend on the machine. Run the benchmarks on your own hardware before drawing conclusions.

## Run

```bash
cd benchmarks
mvn -q -DskipTests dependency:build-classpath -Dmdep.outputFile=target/cp.txt
mvn -q -DskipTests compile
java -cp "target/classes:$(cat target/cp.txt)" org.openjdk.jmh.Main ExecutorBenchmark -prof gc
```

`-prof gc` adds allocation per operation. The full run takes several minutes.

Memory probe (one JVM per variant, prints RSS and platform thread counts while requests are in flight):

```bash
java -cp "target/classes:$(cat target/cp.txt)" com.bedrock.bench.MemoryProbe virtual 500 3
java -cp "target/classes:$(cat target/cp.txt)" com.bedrock.bench.MemoryProbe platform200 500 3
```

## Results

### Latency of a batch of 500 concurrent requests (50 ms handler)

| Server | Mean (ms/op) | Error (99.9%) | Allocation (MB/op) |
|--------|--------------|---------------|--------------------|
| `virtual` | 97.3 | ± 10.1 | 30.2 |
| `platform200` | 157.9 | ± 5.9 | 33.2 |
| `bedrock` | 1417.9 | ± 1514.9 | 32.5 |

Allocation includes the client, which is the same code for all three. It is not a measure of server memory.

**The `bedrock` row was measured with a fix.** Before the fix, `BedrockApp` created its `HttpServer` with backlog
`0`. The JDK's small default queue overflowed under a burst of 500 connections, the extra connections waited for
TCP retransmission, and the batch took a multiple of about one second. The row then read 1418 ± 1515 ms.

`BedrockApp` now defaults to backlog `1024` (`DEFAULT_ACCEPT_BACKLOG`), so the row above is the same executor
with the same backlog as the raw servers: 95 ± 4 ms. The `bedrock-core` 3.0.1 artifact contains this fix. The row
above was measured with the framework built from this repository, which is the same code. To reproduce it, put the
built framework classes first on the classpath:

```bash
java -cp "../bedrock-core/target/classes:target/classes:$(cat target/cp.txt)" \
    org.openjdk.jmh.Main ExecutorBenchmark -p server=bedrock -prof gc
```

See ADR 002, section 5.

### Memory with requests in flight

`MemoryProbe` sends N requests whose handler waits 3 s, samples while they are in flight, and reports
RSS and platform thread counts. Each variant runs in its own JVM.

| Server | N | Platform threads (before → during) | RSS delta (KB) |
|--------|---|------------------------------------|----------------|
| `virtual` | 500 | 9 → 26 | 34,484 |
| `platform200` | 500 | 9 → 225 | 51,700 |
| `virtual` | 2000 | 9 → 26 | 126,388 |
| `platform200` | 2000 | 9 → 225 | 89,324 |

How to read this table:

- **Platform threads** is the clearest number. The pool holds 200 threads whatever N is, and the virtual
  variant holds about 26, the exact breakdown of those 26 was not measured.
- **RSS** includes the in-process client, so absolute values are high. The delta for `platform200` at N = 2000 is
  lower than `virtual` because the pool queues requests: at the sampling moment only 200 handlers are running.
  The two variants are not holding the same number of in-flight requests at that point, so this row does not show
  that the platform model uses less memory.

## What this does and does not show

- Under 500 simultaneous requests that each wait 50 ms, a thread per request finishes the batch faster than a pool
  of 200 platform threads, because all requests run at once. The pool needs about 2.5 waves.
- With a pool, the concurrency limit is a feature for protecting a downstream resource, and a cost for latency.
  Virtual threads remove that limit, so the limit has to come from elsewhere: a connection pool, a semaphore, or the
  database itself.
- These benchmarks do not measure CPU-bound handlers. For CPU-bound work, virtual threads do not add capacity.
- Only one handler shape was tested. Results will change with a different wait time, payload size, or
  concurrency.
