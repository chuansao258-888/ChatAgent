# P3 High-Concurrency Scaling, TTFT & Overload Verification (`single-turn-closed-v4`)

Follow-up verification on branch `feat/backend-performance-baseline` (code checkpoint `65f99cf`,
JAR SHA-256 `6732c89e3f7552fe80f92583618f566d249edd72f882bfd56ed1133efa980a11`) on the same
Windows desktop and isolated `chatagent-loadtest` stack.

Historical `BENCHMARK_RESULTS.md`, P1-C baseline `BASELINE_V4.md`, and P2 fixed-B0 comparison
`P2_COMPARISON_V4.md` are preserved read-only.

## P3 Changes Evaluated (`65f99cf`)

- **P3-A1 (`P3-01`)**: Removed unused `AsyncConfig.modelStreamExecutor`, tuned `taskExecutor` (`4/16/32`), enabled 15s graceful shutdown across async pools.
- **P3-A2 (`P3-02`)**: Retained single-threaded `sseRedisDispatchExecutor` as container serializer and added 8-shard per-`streamKey` ordered `SseShardedDispatcher` (strict per-session FIFO + cross-session slow-client isolation).
- **P3-A3 (`P3-06`)**: Incremental chunk SSE streaming for no-citation final answers in `AgentMessageBridgeImpl` with cumulative split-marker safety guard (`<...`, `{"name":`) and preserved `finalRepairReason` + `TURN_ROLLBACK`.
- **P3-A4 (`P3-07`)**: Added `AgentSessionFileSummaryResolver.resolveForSession(sessionId, agentId)` to eliminate redundant `chat_session` DB lookup inside Tx A.
- **P3-B (`P3-03` / `P3-04`)**: Slimmed `application.yaml` (402 -> 298 lines, 124 redundant default leaf keys removed, zero runtime drift verified by `ConfigurationDefaultsParityTest` across 18 properties classes), configured `spring.task.scheduling.pool.size=4`, shrank `OutboxPollingPublisher` immediate pool to 1 thread.

## 1. Fixed-B0 Regression & TTFT Verification (5 Users x 60s Preflight)

Same fixed B0 configuration (`agentConcurrency=5, agentPrefetch=5, hikariMaximumPoolSize=10, outboxPollIntervalMs=500, outboxBatchSize=10`):

| Cohort | Run ID | Submitted / Successful | `deliveryFailed` | Window TPS | HTTP P50/P95/P99 (ms) | **FirstText TTFT P50/P95/P99 (ms)** | Done P50/P95/P99 (ms) | Hikari Peak (Pend) |
| --- | --- | --- | ---: | ---: | --- | --- | --- | --- |
| **P1-C B0** | `capacity-ffde41f56462` | `275 / 275` | `0` | `4.5000` | - | - | - | - |
| **P2 (5/5/10)** | `capacity-499996da2544` | `427 / 427` | `0` | `7.0333` | `133 / 152 / 166` | `581 / 619 / 681` | `582 / 620 / 683` | `2/10 (0)` |
| **P3 (5/5/10)** | `capacity-98c9a1dbaed0` | `427 / 427` | `0` | **`7.0500`** | `133 / 145 / 165` | **`268 / 304 / 359`** (**`-53.9%` P50, `-50.9%` P95**) | `586 / 622 / 694` | `2/10 (0)` |

Smoke verification (`capacity-b177ce7efbf7`, `b0-preflight-20261214043348`): `1/1`, `FirstText=742 ms`, `Done=1073 ms`, `deliveryFailed=0`, `evidenceValid=true`, `cleanupVerified=true`.

## 2. Single-Factor Concurrency Scaling (`agentConcurrency=20, agentPrefetch=2, hikari=20`)

All other parameters identical (`outboxPollIntervalMs=500, outboxBatchSize=10, mockTtftMs=100, mockStreamTotalMs=200, limiters off`):

| Cohort | Run ID | Users x Duration | Submitted / Successful | `deliveryFailed` | In-Window / Tail | **Window TPS** | HTTP P50/P95/P99 (ms) | **TTFT P50/P95/P99 (ms)** | **Done P50/P95/P99 (ms)** | Hikari Peak (Pend) |
| --- | --- | --- | --- | ---: | --- | ---: | --- | --- | --- | --- |
| **P1-C B0 (5/5/10)** | 3-run median | `20u x 300s` | `3402 / 3400` | `5 / 10,198` | - | `11.2667` | `128 / 138 / 152` | `1633 / 2038 / 2167` | `1634 / 2039 / 2168` | `7/10` (max `10/10`, pend `11`) |
| **P2 B0 (5/5/10)** | 3-run median | `20u x 300s` | `3308 / 3308` | `0 / 9,931` | - | `10.9600` | `130 / 140 / 152` | `1718 / 2187 / 2226` | `1718 / 2188 / 2226` | `5/10 (0)` |
| **P3 S1 (20/2/20)** | `capacity-c567ad65a3e0` | `20u x 60s` | **`1603 / 1603`** (`100%`) | **`0`** | `1584 / 19` | **`26.4000`** (**`2.34x` B0**) | `135 / 170 / 546` | **`274 / 372 / 1394`** (**`-83.2%` P50**) | **`587 / 698 / 1812`** (**`-64.1%` P50**) | `15/20 (0)` |
| **P3 S2 (20/2/20)** | `capacity-ed31bbd2958f` | `50u x 60s` | **`2347 / 2347`** (`100%`) | **`0`** | `2299 / 48` | **`38.3167`** (**`3.40x` B0**) | `141 / 228 / 977` | **`750 / 1015 / 2810`** | **`1057 / 1369 / 3139`** | `15/20 (0)` |
| **P3 K1 (20/2/20, knee)** | `capacity-ed766b205e8b` | `100u x 60s` | **`2342 / 2342`** (`100%`) | **`0`** | `2244 / 98` | **`37.4000`** (`3.32x` B0) | `140 / 279 / 1390` | `1889 / 2831 / 5382` | `2195 / 3199 / 5843` | **`20/20 (7)`** |
| **P3 K2 (20/2/20, sat)** | `capacity-bc5e2c3df363` | `150u x 60s` | **`2295 / 2295`** (`100%`) | **`0`** | `2145 / 150` | `35.7500` (`3.17x` B0) | `142 / 1876 / 1999` | `3107 / 4967 / 7703` | `3421 / 5314 / 8085` | **`20/20 (130)`** |
| **P3 K3 (3000ms slow LLM)** | `capacity-8641c8c2f17c` | `50u x 60s` (`500+2500ms`) | **`390 / 390`** (`100%`) | **`0`** | `340 / 50` | **`5.6667`** (`0% KO`) | `542 / 1284 / 1347` | **`5930 / 6994 / 9608`** (`2.57s` ahead of Done) | `8500 / 9580 / 12177` | `19/20 (0)` |

Note: S1 and S2 are 60-second controlled scaling probes (not 3x300s formal B0 batches, because `baseline-resources.ps1` enforces `hikari=10` for the frozen B0 protocol). Raw artifacts (`turn-ledger.jsonl`, `injection.json`, `pool.jsonl`, `resources.json`) are retained locally under `tools/gatling/artifacts/`.

## 3. Dual-Limiter Overload Protection Verification (Live)

| Layer | Artifact Directory | Verdict | Measured Result |
| --- | --- | --- | --- |
| **Entry Rate Limiter** (`run-entry-rate-limit.ps1`) | `entryratelimitsimulation-20261214-044450-fd7e1b72` | **PASS** (`exit=0`, `reconciled=true`) | 20-request burst: `2` allowed, `18` fast-rejected (`entry-envelope-audit`), `0%` Gatling KO, P50 `172 ms` / max `337 ms`. |
| **Agent-Run Capacity Limiter** (`run-agent-capacity.ps1`) | `agentcapacitysimulation-20261214-044520-6a537d28` | **PASS** (`exit=0`, `reportable=true`) | 8 concurrent turns vs Redis permit cap `3`: `8/8` completed (`completionRatio=1.0`, `0%` KO, `reason=agent-capacity-proved`), permits drained to `0`. |

## Limitations & Engineering Conclusions

1. **TTFT breakthrough**: incremental chunk SSE (`P3-06`) cut client TTFT P50 from `581 ms -> 268 ms` (`-53.9%`) in 5-user preflight and from `1633 ms -> 274 ms` (`-83.2%`) at 20 users with `conc=20`, with `0` delivery failures across `4,378` turns (`427 + 1,603 + 2,347 + 1`).
2. **Throughput scaling confirmed**: raising `agent-concurrency` (`5 -> 20`), lowering `agent-prefetch` (`5 -> 2`), and sizing Hikari (`10 -> 20`) scaled 20-user throughput **2.34x** (`11.27 -> 26.40 tps`) and 50-user throughput **3.40x** (`38.32 tps`), with `0` Hikari waiters (`peakActive=15/20`).
3. **HTTP entrance headroom**: even at 50 concurrent users (`38.32 tps`), `POST /api/chat-messages` held `HTTP P50=141 ms, P95=228 ms` and `0` pool waiters — proving synchronous HTTP planning is not yet a bottleneck under 50-user load, and justifying deferring breaking async-planning protocol changes to P4 (see `docs/plans/BACKEND_P4_ASYNC_PLANNING_AND_JDK21_PLAN.md`).
4. **Mandatory limits (PK-013, PK-014, PK-015, PK-018, PK-019)**: `capacity-test` uses an in-process stub model bypassing real provider latency, `RoutingLLMService`, fallback, and circuit state; load generator, backend, and infra are co-located on one Windows desktop. These figures are application-path engineering evidence, not production capacity.
