# P4 Track A - JDK 21 + Virtual Threads & 200-User Extreme Stress Report (`single-turn-closed-v4`)

Verification of JDK 21.0.13.1 LTS + Spring Virtual Threads (`042c541`) on the same Windows desktop
(16 logical CPUs, 16 GB RAM) and isolated `chatagent-loadtest` stack, with
`-Djdk.tracePinnedThreads=short` enabled on every backend run.

## Changes Evaluated (`042c541`)

- Upgraded `chatagent/pom.xml` `<java.version>` from `17` to `21`; removed 3 stale Lombok `1.18.32` pins so Spring Boot 3.5.8 manages `1.18.42`.
- Fixed the sole virtual-thread pinning site in `RoutingLLMService.java` (`commit()` / `bufferOrDispatch()`): replaced `synchronized (lock)` with `ReentrantLock` and executed SSE/Redis downstream callbacks outside the lock.
- Enabled `spring.threads.virtual.enabled: true` (Tomcat + `@Scheduled`) and capped virtual scheduled concurrency via `spring.task.scheduling.simple.concurrency-limit: 4`.
- Bound `VirtualThreadTaskExecutor("agent-mq-vt-")` to `agentRunListenerContainerFactory` in `MqRuntimeConfiguration.java` while keeping `RedisSseConfiguration` (8-shard FIFO), `summaryExecutor`, `vdpExecutor`, and `ingest` consumers platform/ordered.
- Full reactor `mvnw clean package` on JDK 21.0.13.1 LTS (including all 44 Docker Testcontainers ITs): **1,558 tests, 0 failures, 0 errors, 0 skipped**.

## JDK 17 vs JDK 21 Virtual Threads Comparison & 200-User Extreme Stress

| Probe | Runtime | Config (`conc/prefetch/hikari`) | Users x Dur (Stub) | Submitted / Succ (`df`) | **Window TPS** | HTTP P50/P95/P99 (ms) | **TTFT P50/P95/P99 (ms)** | **Done P50/P95/P99 (ms)** | Hikari Peak (`pend`) | Pinning Hits |
| --- | --- | --- | --- | --- | ---: | --- | --- | --- | --- | ---: |
| **B0 Baseline** | JDK 17 | `5 / 5 / 10` | `20u x 300s (300ms)` | `3402 / 3400` (`5/10198`) | `11.27` | `128 / 138 / 152` | `1633 / 2038 / 2167` | `1634 / 2039 / 2168` | `10/10 (11)` | - |
| **S2 (JDK 17)** | JDK 17 | `20 / 2 / 20` | `50u x 60s (300ms)` | `2347 / 2347` (`0`) | `38.32` | `141 / 228 / 977` | `750 / 1015 / 2810` | `1057 / 1369 / 3139` | `15/20 (0)` | - |
| **V1 (JDK 21 VT)** | **JDK 21 VT** | `20 / 2 / 20` | `50u x 60s (300ms)` | `2314 / 2314` (`0`) | `37.73` | `145 / 261 / 933` | `738 / 1104 / 2965` | `1046 / 1509 / 3306` | `20/20 (21)` | **`0`** |
| **K1 (JDK 17)** | JDK 17 | `20 / 2 / 20` | `100u x 60s (300ms)` | `2342 / 2342` (`0`) | `37.40` | `140 / 279 / 1390` | `1889 / 2831 / 5382` | `2195 / 3199 / 5843` | `20/20 (7)` | - |
| **V2 (JDK 21 VT)** | **JDK 21 VT** | `20 / 2 / 20` | `100u x 60s (300ms)` | `2372 / 2372` (`0`) | `37.88` | `144 / 324 / 977` (`-29.7%` P99) | `1914 / 2940 / 4599` (`-14.5%` P99) | `2220 / 3329 / 4946` (`-15.4%` P99) | `20/20 (50)` | **`0`** |
| **K3 (JDK 17 slow)** | JDK 17 | `20 / 2 / 20` | `50u x 60s (3000ms)` | `390 / 390` (`0`) | `5.67` | `542 / 1284 / 1347` | `5930 / 6994 / 9608` | `8500 / 9580 / 12177` | `19/20 (0)` | - |
| **V3 (JDK 21 VT slow)** | **JDK 21 VT** | **`50 / 1 / 20`** | `50u x 60s (3000ms)` | **`755 / 755`** (`0`) | **`11.75`** (**`+107%` / `2.07x`**) | `543 / 1056 / 1130` | **`1095 / 2422 / 3028`** (**`-81.5%` P50**) | **`3682 / 5137 / 5793`** (**`-56.7%` P50**) | `18/20 (16)` | **`0`** |
| **X1 EXTREME (JDK 21 VT)** | **JDK 21 VT** | **`50 / 2 / 30`** | **`200u x 60s (300ms)`** | **`3135 / 3135`** (`0`, `0% KO`) | **`48.93`** (**`4.34x` B0**) | **`166 / 1095 / 1304`** | `2903 / 6008 / 8316` | `3220 / 6380 / 8657` | `30/30 (51)` | **`0`** |

Run IDs: V1 `capacity-124144d9483d`, V2 `capacity-df5f1083f3fd`, V3 `capacity-70a06c93a054`, X1 `capacity-ce01c65c1d50`.

## Key Engineering Takeaways

1. **Zero virtual-thread pinning**: `-Djdk.tracePinnedThreads=short` reported **`0`** carrier-thread pinning events across all 4 JDK 21 virtual-thread runs (`8,576` total turns up to 200 concurrent users).
2. **Massive slow-LLM concurrency win (V3)**: running 50 virtual-thread MQ consumers against a 3,000 ms slow LLM doubled throughput (`5.67 -> 11.75 tps`, **+107%**) and slashed TTFT P50 by **-81.5%** (`5,930 -> 1,095 ms`) with `0% KO` and `0` delivery failures.
3. **200-user single-host extreme limit (X1)**: reached **`48.93 tps`** (**4.34x** original B0 baseline `11.27 tps`, ~2,936 turns/min) with **`3,135 / 3,135` (100.00%)** completion, `0% KO`, `0` delivery failures, and HTTP P50 `166 ms` even with Gatling + backend + Postgres + Redis + RabbitMQ co-located on one 16-core / 16 GB desktop.
4. **Mandatory limits (PK-013, PK-014, PK-015, PK-018, PK-019)**: synthetic in-process stub model, co-located Windows desktop, limiters disabled during scaling probes (limiters verified separately in `P3_SCALING_V4.md`).
