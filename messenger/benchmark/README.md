# Messenger scale benchmark

Run from the repository root with Java 17, Node.js 24 and npm. Use a disposable PostgreSQL instance and database with a dedicated test login. The runner creates synthetic website accounts, friendships, conversations and messages. It launches the website-session fixture and Messenger replicas on ephemeral loopback ports. Use a dedicated local Redis server for the two-replica run.

These examples start disposable services with Docker. Run each command in a separate terminal and wait for both services to accept connections.

```sh
docker run --rm --name messenger-bench-pg -p 127.0.0.1:15432:5432 -e POSTGRES_USER=messenger_bench -e POSTGRES_PASSWORD=benchmark-only -e POSTGRES_DB=messenger_benchmark postgres:17
docker run --rm --name messenger-bench-redis -p 127.0.0.1:16379:6379 redis:7
```

A local PostgreSQL and Redis installation also works. Use a fresh database named `messenger_benchmark` or `messenger_benchmark_<suffix>` and give the test login ownership. Each run leaves its data in the database. Start with a fresh database for comparisons. With the Docker setup, stop both containers with `docker stop messenger-bench-pg messenger-bench-redis` after the runs.

```sh
./mvnw -f messenger/pom.xml package -DskipTests
npm ci --prefix messenger/benchmark --omit=optional
export BENCH_JAR=messenger/target/messenger-0.1.0-SNAPSHOT.jar
export MESSENGER_DB_URL=jdbc:postgresql://127.0.0.1:15432/messenger_benchmark
export MESSENGER_DB_USER=messenger_bench
export MESSENGER_DB_PASSWORD=benchmark-only
export MESSENGER_REDIS_ENABLED=true
export SPRING_DATA_REDIS_URL=redis://127.0.0.1:16379
node messenger/benchmark/messenger-scale-benchmark.mjs
```

On Windows, use `.\mvnw.cmd` and set the same values with PowerShell assignments such as `$env:MESSENGER_REDIS_ENABLED = 'true'`. Run the same npm and Node commands.

| Optional variable | Default | Purpose |
| --- | --- | --- |
| `BENCH_REPLICAS` | `2` | Set to `1` and set `MESSENGER_REDIS_ENABLED=false` for a single-instance run. Set `BENCH_JAR` to a separately built `38c7265` JAR to reproduce the historical baseline. |
| `BENCH_JAVA` | `java` | Java executable or absolute path. |
| `BENCH_PAIRS` | `8` | Test pairs and concurrent sends per round in the independent-pairs workload. Each pair holds two WebSockets open in both workloads. |
| `BENCH_ROUNDS` | `15` | Rounds in each workload. Each round waits for its sends and recipient reads to settle. |
| `BENCH_HOT_CONCURRENCY` | `8` | Concurrent sends per round to one conversation in the hot workload. Other pairs stay connected. |

The runner opens both sockets per pair, waits for the initial hints and sends one warm-up message per pair. For two replicas it pins all sending traffic to the first instance and the receiving sockets and history reads to the second. It emits one JSON line per measured workload. `messages` counts sends that received a successful response and were observed by the recipient. `failures` counts failed sends or missing recipient reads. A setup error or failed measurement makes the command exit nonzero.

Send P95 runs from POST start through receipt and parsing of the response. Recipient P95 runs from the same start until a WebSocket-triggered cursor pull returns the message. Throughput counts successful deliveries over the entire measured workload, including waits for recipient reads. Percentiles use successful samples and the nearest-rank method.

## Recorded baseline

These measurements came from the prepared runner on Windows 11 with Java 17, embedded PostgreSQL 19 and a Ryzen 7745HX. The single instance used committed build `38c7265`. The two-instance run used integration build `e1d08c7` with Redis. Each row held 16 WebSockets open and attempted 120 messages in 15 rounds of eight concurrent sends.

| Build and replicas | Workload | Delivered | Failures | Messages/s | Send P95 (ms) | Recipient P95 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| `38c7265`, one | Independent pairs | 120 | 0 | 26.79 | 29.6 | 307.2 |
| `38c7265`, one | Hot conversation | 120 | 0 | 30.84 | 32.1 | 270.5 |
| `e1d08c7`, two with Redis | Independent pairs | 120 | 0 | 27.70 | 42.9 | 300.9 |
| `e1d08c7`, two with Redis | Hot conversation | 120 | 0 | 30.69 | 43.0 | 267.7 |

Each row is one short, fixed-concurrency run on one machine with synthetic users and loopback networking. The runner exercises the public API and WebSocket without a browser or reverse proxy. Recipient P95 includes the server's notification flush and the HTTP history request. The builds differ, so the table cannot isolate replica count or Redis as a cause of latency changes. These measurements cover only the stated workload and environment.
