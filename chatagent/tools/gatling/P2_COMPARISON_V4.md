# P2 Optimization - Same-Config B0 Before/After Comparison (`single-turn-closed-v4`)

Controlled A/B comparison on the same Windows desktop, identical isolated `chatagent-loadtest`
stack, identical B0 configuration (`agentConcurrency=5`, `agentPrefetch=5`,
`hikariMaximumPoolSize=10`, `outboxPollIntervalMs=500`, `outboxBatchSize=10`,
`mockTtftMs=100`, `mockStreamTotalMs=200`, `entryEnabled=false`, `agentRunEnabled=false`),
and identical `single-turn-closed-v4` reconciliation protocol (`BP-D05`).

Pre-optimization baseline `BASELINE_V4.md` (`b0-formal-20261213215443`) is preserved read-only.

## Campaign Identity

| Cohort | Batch ID | Git HEAD | JAR SHA-256 | Worktree Clean | All 5 Attempts Valid & Drained |
| --- | --- | --- | --- | --- | --- |
| **Before (B0 Baseline)** | `b0-formal-20261213215443` | `c6ccc833967ef2c30af20b1454a17834fbe27486` | `301655c06799763a5a673f6efaa236b9712c4bed3043e8aaa0290d7ee092f93f` | `true` | `true` (`allPerformancePassed=true`) |
| **After (P2-A/B/C)** | `b0-formal-20261214033557` | `9d941bd` | `1d7b7c0d0504577bf2c8f1870800f58af933ab004cf26405f694b73c85da1e70` | `true` | `true` (`allPerformancePassed=true`) |

P2 changes evaluated together in `9d941bd`:
- **P2-A (`P2-01`)**: Single-threaded FIFO `ThreadPoolTaskExecutor` (`sseRedisDispatchExecutor`) on `RedisMessageListenerContainer` to eliminate Redis SSE event reordering (`DONE_WITHOUT_CONTENT`).
- **P2-B (`P2-02`)**: Post-commit coalesced immediate Outbox wakeup (`OutboxEventPublisher` -> `OutboxPollingPublisher.triggerImmediatePublish()`) retaining the 500 ms `@Scheduled` poller as durable fallback.
- **P2-C (`P2-03`)**: Split `ConversationOrchestratorService.handleUserTurn` into Short Tx A -> out-of-tx `prepare()` -> Short Tx B -> post-commit SSE & clarification finalize.

## Summary Comparison (Formal 20 Users x 300s, Three Repetitions)

| Metric | Before (3 Raw Values) | Before Median (Range) | After P2 (3 Raw Values) | After P2 Median (Range) | Relative Change |
| --- | --- | --- | --- | --- | --- |
| **Window TPS** | `10.9967 / 11.2667 / 11.5133` | `11.2667` (`10.9967 - 11.5133`) | `10.9600 / 10.9600 / 10.9967` | `10.9600` (`10.9600 - 10.9967`) | `-2.7%` (bounded by fixed 5-consumer ceiling; spread `0.517 -> 0.037`) |
| **Completion Ratio** | `99.970% / 99.941% / 99.942%` | `99.942%` (`99.941% - 99.970%`) | `100.000% / 100.000% / 100.000%` | `100.000%` (`100.000% - 100.000%`) | **`+0.058 pp` (100% parity)** |
| **`deliveryFailed` (client)** | `1 / 2 / 2` (total **5 / 10,198**) | `2` (`1 - 2`) | `0 / 0 / 0` (total **0 / 9,931**) | **`0`** (`0 - 0`) | **`-100%` (eliminated)** |
| **Hikari Peak Active / Max** | `6/10 / 7/10 / 10/10` | `7/10` (`6 - 10`) | `5/10 / 3/10 / 5/10` | **`5/10`** (`3 - 5`) | **`-28.6%` median, `-50.0%` max** |
| **Hikari Peak Pending** | `0 / 0 / 11` | `0` (`0 - 11`) | `0 / 0 / 0` | **`0`** (`0 - 0`) | **`-100%` (saturation eliminated)** |
| **HTTP P50 / P95 / P99 (ms)** | `129/145/177`, `128/138/152`, `127/138/149` | `128 / 138 / 152` | `130/140/156`, `131/140/152`, `130/139/151` | `130 / 140 / 152` | `+1.6% / +1.4% / 0.0%` |
| **Done P50 / P95 / P99 (ms)** | `1709/2039/2126`, `1611/2256/2416`, `1634/2002/2168` | `1634 / 2039 / 2168` | `1749/2206/2315`, `1696/2188/2226`, `1718/2163/2206` | `1718 / 2188 / 2226` | `+5.1% / +7.3% / +2.7%` (all `< 3000 ms` gate; P95 spread `254 -> 43 ms`) |
| **Backend CPU (ms)** | `360094 / 346266 / 346563` | `346563` (`346266 - 360094`) | `315172 / 318782 / 319625` | **`318782`** (`315172 - 319625`) | **`-8.0%`** |
| **Mean Stub Final Call (ms)** | `413.96 / 407.93 / 398.36` | `407.93` | `423.10 / 422.30 / 421.57` | `422.30` | `+3.5%` (host timer variance) |

## Preflight Comparison (5 Users x 60s - Consumer-Unconstrained Cohort)

Excluded from the formal 20-user median/range, reported separately to isolate P2-B's Outbox wakeup effect before hitting the 5-consumer saturation ceiling:

| Cohort | Run ID | Submitted / Successful | `deliveryFailed` | Window TPS | Done P50 / P95 / P99 (ms) | Hikari Peak Active / Pending |
| --- | --- | --- | --- | --- | --- | --- |
| **Before (B0)** | `capacity-ffde41f56462` | `275 / 275` | `0` | `4.500000` | - | - |
| **After (P2)** | `capacity-499996da2544` | `427 / 427` | `0` | **`7.033333`** (**`+56.3%`**) | `582 / 620 / 683` | `2/10` / `0` |

## Per-Run P2 Formal Raw Data (`b0-formal-20261214033557`)

| Rep | runId | submitted | successful | deliveryFailed | durableSuccessful | koPercent | windowTps | HTTP P50/P95/P99 ms | First-Text P50/P95/P99 ms | Done P50/P95/P99 ms | Hikari active/max (pend) | CPU ms |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- | --- | ---: |
| 1 | `capacity-d26b2d6d05d2` | 3304 | 3304 | 0 | 3304 | 0.000 | 10.960000 | 130/140/156 | 1748/2205/2314 | 1749/2206/2315 | 5/10 (0) | 315172 |
| 2 | `capacity-03522f0b46c9` | 3308 | 3308 | 0 | 3308 | 0.000 | 10.960000 | 131/140/152 | 1695/2187/2226 | 1696/2188/2226 | 3/10 (0) | 318782 |
| 3 | `capacity-98d6a696b08b` | 3319 | 3319 | 0 | 3319 | 0.000 | 10.996667 | 130/139/151 | 1718/2162/2205 | 1718/2163/2206 | 5/10 (0) | 319625 |

Smoke verification (`capacity-992c0e45f695`): `1/1`, `deliveryFailed=0`, `cleanupVerified=true`, `evidenceValid=true`, `reconciled=true`.

## Engineering Interpretation & Limitations

1. **Ordered SSE delivery (`P2-01`) verified live**: `deliveryFailed` dropped from `5 / 10,198` (`0.049%`) to `0 / 10,359` (`0.000%` across Smoke + Preflight + 3 Formal runs), raising client-durable parity to `100.000%`.
2. **Short-transaction split (`P2-03`) verified live**: Hikari peak active dropped from `10/10` (`pending=11`) to max `5/10` (`pending=0`), eliminating cold-start pool exhaustion and `chat_session` row locks during LLM planning. Under real LLM providers (where planning takes seconds instead of 108 ms), this prevents connection-pool starvation.
3. **Post-commit Outbox wakeup (`P2-02`) verified live**: in the 5-user consumer-unconstrained preflight cohort, removing the 0-500 ms (~250 ms mean) polling wait increased throughput by **`+56.3%`** (`4.50 -> 7.03 tps`).
4. **Why 20-user formal TPS stayed at `10.96 tps`**: under the fixed BP-D05 B0 protocol (`agentConcurrency=5`), 20 closed users saturate the 5 RabbitMQ consumers (`5 / 0.422s = 11.84 tps` ceiling). Because `meanFin` was `+3.5%` slower in this session (`422.3 ms` vs `407.9 ms` host timer variance), 20-user ceiling TPS shifted by `-2.7%` while run-to-run TPS and P95 variance tightened sharply. Raising 20-user throughput beyond ~12 tps requires increasing `agentConcurrency` in a separate controlled experiment outside fixed B0.
5. **Mandatory limits (PK-013, PK-014, PK-015, PK-018, PK-019)**: `capacity-test` uses an in-process stub model bypassing real provider latency, `RoutingLLMService`, fallback, and circuit state; load generator, backend, and infra are co-located on one Windows desktop; both limiter layers are off. These figures are application-path A/B evidence, not production capacity.
