# Baseline v4 B0 - Independent Publication

Independent `single-turn-closed-v4` formal B0 publication. `BENCHMARK_RESULTS.md` is
historical v3 evidence, preserved read-only and never used as a baseline here.

## Campaign identity

| Field | Value |
| --- | --- |
| Batch ID | `b0-formal-20261213215443` |
| Workload version | `single-turn-closed-v4` |
| Git HEAD | `c6ccc833967ef2c30af20b1454a17834fbe27486` |
| Source SHA-256 | `e6a4ba2777e4789f1292012343931d30038e5a59bb49db6de0b5bdec0d140a98` |
| JAR SHA-256 | `301655c06799763a5a673f6efaa236b9712c4bed3043e8aaa0290d7ee092f93f` |
| Started (UTC) | 2026-12-13T13:54:42.5198210Z |
| Finished (UTC) | 2026-12-13T14:15:13.1985083Z |
| Machine | 16 logical processors, 17024741376 bytes RAM, OS 10.0.26300 |
| Effective B0 config | concurrency 5, prefetch 5, Hikari 10, outbox 500 ms/10, stub TTFT 100 ms / total 200 ms, entry limiter off, agent-run limiter off |

## Formal B0 summary (three repetitions)

| Metric | Value |
| --- | --- |
| Median window TPS | 11.266667 |
| Min window TPS | 10.996667 |
| Max window TPS | 11.513333 |
| All performance gates passed | true |
| Compliance verdict | PASS - all three formal repetitions met the frozen performance gates. |

The median and range cover the three formal 20-user / 300-second repetitions only.
Smoke and Preflight are verification attempts and are excluded from these statistics.

## Formal reconciliation and throughput

| Rep | runId | submitted | successful | terminalFailed | deliveryFailed | durableSuccessful | timedOut | interrupted | finalInFlight | setupFailed | completionRatio | koPercent | windowTps | tailCompleted | HTTP P50/P95/P99 ms | First-Text P50/P95/P99 ms | Done P50/P95/P99 ms |
| ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- |
| 1 | `capacity-6c6a6ce83397` | 3320 | 3319 | 1 | 1 | 3320 | 0 | 0 | 0 | 0 | 0.999699 | 0.000 | 10.996667 | 20 | 129/145/177 | 1709/2038/2125 | 1709/2039/2126 |
| 2 | `capacity-6a691d4bee83` | 3402 | 3400 | 2 | 2 | 3402 | 0 | 0 | 0 | 0 | 0.999412 | 0.000 | 11.266667 | 20 | 128/138/152 | 1610/2254/2415 | 1611/2256/2416 |
| 3 | `capacity-15186c551cb6` | 3476 | 3474 | 2 | 2 | 3476 | 0 | 0 | 0 | 0 | 0.999425 | 0.000 | 11.513333 | 20 | 127/138/149 | 1633/2001/2167 | 1634/2002/2168 |

## Formal resources and model-stage work

| Rep | runId | poolPeakActive/max | poolPeakPending | backendCpuMs | backendCpuMsPerSecond | peakBackendWorkingSetBytes | minAvailableMemoryBytes | finalReady/finalUnacknowledged | finalPermits | finalPendingOutbox | planner/decision/final calls | mean planner ms | mean final ms |
| ---: | --- | --- | ---: | ---: | ---: | ---: | ---: | --- | ---: | ---: | --- | ---: | ---: |
| 1 | `capacity-6c6a6ce83397` | 6/10 | 0 | 360094 | 1174.371 | 1353506816 | 1627025408 | 0/0 | 0 | 0 | 3320/0/3320 | 107.723 | 413.960 |
| 2 | `capacity-6a691d4bee83` | 7/10 | 0 | 346266 | 1126.860 | 1459253248 | 3031384064 | 0/0 | 0 | 0 | 3402/0/3402 | 107.766 | 407.927 |
| 3 | `capacity-15186c551cb6` | 10/10 | 11 | 346563 | 1117.127 | 1453658112 | 3292209152 | 0/0 | 0 | 0 | 3476/0/3476 | 107.098 | 398.356 |

## Smoke and Preflight verification (excluded from the formal median and range)

| Purpose | runId | submitted | successful | windowTps | terminalFailed | deliveryFailed | durableSuccessful | completionRatio | cleanupVerified | evidenceValid | reconciled |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- | --- |
| Smoke | `capacity-08a753ba3b2d` | 1 | 1 | 0.000000 | 0 | 0 | 1 | 1.000000 | true | true | true |
| Preflight | `capacity-ffde41f56462` | 275 | 275 | 4.500000 | 0 | 0 | 275 | 1.000000 | true | true | true |

## Tracked v4 denominator

Failed, aborted and preflight attempts stay in the tracked denominator so the
publication record cannot silently drop them (PK-022).

| runId | purpose | reportable | resultReason | invalidClassification | invalidReason |
| --- | --- | --- | --- | --- | --- |
| `capacity-08a753ba3b2d` | Smoke | false | smoke-verification |  |  |
| `capacity-15186c551cb6` | Formal | true | all-reportability-gates-passed |  |  |
| `capacity-24fbe361fe9f` | Smoke | false | attempt-invalid-retained | cleanup-unverified | CLEANUP_UNVERIFIED, EVIDENCE_INVALID, RUNNER_EXIT_NONZERO |
| `capacity-3046a25d6773` | Smoke | false | attempt-invalid-retained | evidence-invalid | EVIDENCE_INVALID, RUNNER_EXIT_NONZERO |
| `capacity-32614c761101` | Smoke | false | attempt-invalid-retained | evidence-invalid | EVIDENCE_INVALID, RUNNER_EXIT_NONZERO |
| `capacity-37425631d412` | Smoke | false | smoke-verification |  |  |
| `capacity-5d8864ca1172` | Smoke | false | smoke-verification |  |  |
| `capacity-6a691d4bee83` | Formal | true | all-reportability-gates-passed |  |  |
| `capacity-6c6a6ce83397` | Formal | true | all-reportability-gates-passed |  |  |
| `capacity-78f0b0dc7a0a` | Smoke | false | smoke-verification |  |  |
| `capacity-82d9c8a3cb8e` | Preflight | false | attempt-invalid-retained | evidence-invalid | EVIDENCE_INVALID, RUNNER_EXIT_NONZERO |
| `capacity-9ff3ef473bb9` | Smoke | false | attempt-invalid-retained | evidence-invalid | EVIDENCE_INVALID, RUNNER_EXIT_NONZERO |
| `capacity-b930ecc4cc52` | Preflight | false | attempt-invalid-retained | evidence-invalid | EVIDENCE_INVALID, RUNNER_EXIT_NONZERO |
| `capacity-dff9e6543d68` | Preflight | false | preflight-verification |  |  |
| `capacity-ffde41f56462` | Preflight | false | preflight-verification |  |  |

## Limitations

- PK-013: this is application-path capacity from a synthetic in-process model stub;
  it bypasses routing fallback, provider SSE and circuit state and is not routing evidence.
- PK-014: synthetic stub latency is not real-provider throughput. The load generator,
  backend and infrastructure are co-located; RabbitMQ ready and unacknowledged counts
  are reported separately and both must be zero at settlement.
- PK-015: both limiter layers are disabled for B0. These values are not limiter
  throughput and must not be quoted as production capacity.
- PK-018: metadata-only provider events can be first-packet signals; the routing fixture,
  not this publication, owns NO_CONTENT modeling.
- PK-019: capacity and resilience profiles are mutually exclusive authorities; this report
  is capacity evidence only.
- BP-D11: `deliveryFailed` is a `terminalFailed` subset (DONE_WITHOUT_CONTENT). A durable
  database SUCCESS alone does not prove the client received content; delivery failures
  never count as success, throughput or successful latency.
- Historical `BENCHMARK_RESULTS.md` is preserved read-only. Its v3 success verdicts
  cannot establish completed-turn performance and are not a baseline.

## Tracked index integrity

| File | SHA-256 | Verification |
| --- | --- | --- |
| `CAPACITY_RUN_INDEX.json` | `6794531f8c99fe2319f19bc81ae6a177782130072df74af012e8c0522e556a56` | exact file bytes after UTF-8 (no BOM) LF write |
| `ARTIFACT_RETENTION_INDEX.json` | `895edcf7ec9e38feb09a9b2c7e47fb35c9dfddfc03857cf2b29dbae23f02596d` | exact file bytes; its capacityAttemptIndexSha256 equals the capacity index hash |

Both hashes are recomputed from the written file bytes. `generatedAt` is the campaign
`finishedAt`, never the wall clock, and v4 entries are sorted by `runId`, so repeating
publication produces byte-for-byte identical files. Existing historical entries keep
their original order and values.
