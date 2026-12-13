# ChatAgent Gatling Evidence Harness

This standalone Maven module exercises real ChatAgent HTTP/SSE, RabbitMQ,
PostgreSQL, and Redis paths. It never belongs to the main reactor test lifecycle.

## Evidence profiles

- `capacity-test`: deterministic in-process no-tool LLM stub; entry and Agent-run
  limiters default off. Use only for application-capacity and limiter evidence.
- `resilience-test`: real `RoutingLLMService` with repository-owned loopback
  provider fixture and placeholder credentials. Use only for first-packet,
  fallback, and circuit evidence.

The profiles are mutually exclusive. Capacity results are not routing evidence,
real-provider throughput, provider pricing, or production capacity.

## Verify locally

From `chatagent/` with `JAVA_HOME` pointing to a JDK 17 root, run the
PowerShell checks and the standalone Gatling simulation. The simulation binds
an ephemeral loopback port and needs no credentials, application or containers.

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\gatling\scripts\test-harness-contract.ps1
$env:JAVA_TOOL_OPTIONS = '-Dfile.encoding=UTF-8'
.\mvnw.cmd -f tools/gatling/pom.xml gatling:test "-Dgatling.simulationClass=com.yulong.chatagent.load.SseTurnContractSimulation"
```

The same entry is the offline contract gate for the P1-B BP-04/BP-05 rules below;
the Maven simulation proves the SSE turn contract only.

Look for `HARNESS_CONTRACT_PASS` and `[BP-02-SSE-CONTRACT] FINAL count=12 verdict=PASS`.
The client drains buffered events immediately after POST and every 20 ms while
waiting. It uses receipt timestamps for the first assistant text and completion.
A normal capacity turn requires nonblank text before a matching `AI_DONE`
with `done=true`. A terminal event without a turn ID, a same-turn error or
rollback, a malformed envelope, or a duplicate completion in the observed
frames invalidates the sample. The client also rejects a batch or cumulative
count of 256 frames or more. Late and foreign events cannot establish success.

`tools\gatling\scripts\test-harness-contract.ps1` is that single entry. Besides
the stack-isolation, reportability, artifact-settlement and legacy-publication
contracts, it now chains the baseline gates in this order:
`test-turn-reconciliation.ps1`, `test-baseline-resources.ps1`,
`test-baseline-accounting.ps1`, `test-baseline-driver.ps1`,
`test-baseline-settlement.ps1`, `test-baseline-monitor.ps1`,
`test-baseline-publication.ps1`, `test-publish-baseline-v4.ps1`. A green
`HARNESS_CONTRACT_PASS` therefore proves the BP-04 and BP-05 rules below as
offline contracts only; it executes no stack,
backend, injection or publication step, and the loopback simulation alone still
proves neither throughput nor end-to-end completion.

## Runner safety

Live diagnostics require the dedicated [load-test Compose stack](../../../docker/README.md#load-test-stack).
The scripts check the local Docker engine, project, service, image, loopback
port bindings and full container IDs. That stack publishes PostgreSQL as
`127.0.0.1:15432` -> container `5432`, so the backend under test reaches the
dedicated database only; the normal stack keeps `5432`. The startup
`BP_CAPACITY_CONFIG` snapshot rejects a Postgres target that is not the expected
loopback instance and port, so the Compose mapping, the guard and the port table
must agree before a run can start. Audit and cleanup queries run inside the
resolved container, independent of the published host port. Fault
tests interrupt this isolated Redis. Keep the development stack stopped. Use a
fresh PowerShell process for each runner so its environment changes stay local.
The runner imports only the database, Redis, RabbitMQ and JWT credentials from
the ignored local file. Never publish raw logs, credentials, access tokens or
request bodies.

The capacity profile uses the real task planner with a deterministic single QA
response. Its planning call adds delay separately from the simulated stream.
`BP_CAPACITY_CONFIG` reports the selected limits and timing parameters.
The Redis failure audit records policy checks and zero chat turns.

## Baseline rehearsal and formal publication (P1-B, P1-C)

P1-B proved this chain as an offline contract: every gate below is exercised by
`test-harness-contract.ps1`. P1-C then executed it live — the formal B0 campaign
`b0-formal-20261213215443` ran Smoke, Preflight and three Formal repetitions on
the reviewed package. Offline contracts alone still cannot establish throughput
or end-to-end completion; only the tracked publication artifacts below carry
baseline numbers.

Build one reviewed package, start the dedicated stack, then rehearse. The
`Baseline` mode is one orchestrated entry: it never reuses an incremental package.

```powershell
Set-Location chatagent
$env:JAVA_HOME = '<JDK 17 root>'; $env:Path = "$env:JAVA_HOME\bin;$env:Path"
.\mvnw.cmd clean package          # clean: deleted mapper resources otherwise survive in target
powershell -NoProfile -ExecutionPolicy Bypass `
  -File tools\gatling\scripts\run-capacity-matrix.ps1 -Mode Baseline -DryRun
powershell -NoProfile -ExecutionPolicy Bypass `
  -File tools\gatling\scripts\run-capacity-matrix.ps1 -Mode Baseline -PreflightOnly
powershell -NoProfile -ExecutionPolicy Bypass `
  -File tools\gatling\scripts\run-capacity-matrix.ps1 -Mode Baseline
```

`-Mode Baseline -DryRun` prints the stage plan (users, seconds, port, attempt
timeout and validation rules) and creates no run directory, backend, driver,
settlement or publication step. `-PreflightOnly` is accepted only together with
`-Mode Baseline` and runs the rehearsal stages `Smoke` then `Preflight`;
without it the campaign appends three `Formal` B0 attempts (20 users, 300 seconds)
and requires a clean git worktree, so a dirty tree runs the rehearsal only.

The chain is proven before any load: `Smoke` is exactly one virtual user and one
turn, and its settlement requires one submitted and one fully reconciled turn plus
the exact no-tool stage totals `plannerCalls=1`, `decisionCalls=0`, `finalCalls=1`
from cumulative process counters, so a polluted or tool-taking snapshot voids it.
A Smoke failure stops the campaign; no number may be produced from an unproven
chain. The `Preflight` stage then runs one closed 5-user, 60-second pass in the
B0 shape: consumer and prefetch 5/5, Hikari 10, Outbox 500 ms/10, both limiter
layers off, 300 ms stub. That 300 ms is one stream split 100 ms first text plus
200 ms remainder, with the planning call adding its own delay; it is not a fixed
whole-turn cost.

The rehearsal never merges with a formal batch, never appears in a summary, and
produces no official v4 publication. Publication belongs to P1-C, after a clean
build has passed review: `baseline-publication.ps1` is an offline v4 evidence
validator only, it dot-sources and never writes or publishes, and the campaign's
publication verdict (`Assert-BaselinePublication`) is reachable only after three
non-stopped formal attempts.

Publish the independent v4 report with the dedicated publisher, which requires an
explicit completed formal campaign (`stoppedEarly=false`, five attempts, three
Formal validated through `Assert-BaselinePublication`) and refuses anything less:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass `
  -File tools\gatling\scripts\publish-baseline-v4.ps1 `
  -CampaignPath tools\gatling\artifacts\baseline-campaign-b0-formal-20261213215443.json
```

It writes `BASELINE_V4.md` and appends the v4 attempts to
`CAPACITY_RUN_INDEX.json` and `ARTIFACT_RETENTION_INDEX.json` while preserving all
historical v2/v3 entries. It leaves `publish-capacity-results.ps1` disabled and
`BENCHMARK_RESULTS.md` untouched.

Each real run gets its own backend process, its own
run directory, its own generated user prefix, a 180-second startup cap and a
12-minute total cap, and records the source SHA, JAR SHA-256, machine shape,
effective parameters, run id, UTC times, exit code and cleanup state. Readiness
is gated on all three signals within the 180-second startup deadline (`/health`,
an observed `BP_CAPACITY_CONFIG` snapshot, and a non-empty `pool.jsonl` stream),
never on `/health` alone. Failed,
premature or invalid attempts stay in the denominator and are never rewritten or
relabelled as valid.

## Per-turn reconciliation (BP-04)

Client success is a candidate, never the result. Each run writes
`turn-ledger.jsonl` with one record per `(runId, sessionId, turnId)`: the
observed timestamps, the HTTP and SSE outcome enums, and a content-present bit.
The ledger holds no message bodies, no credentials and no URL query strings.

Rules the ledger and the runner must satisfy:

- Registration, session-creation and subscription failures are counted as
  `setupFailed`, separately from turn outcomes. Any nonzero count blocks release.
- `submitted` starts before the POST is issued and must equal
  `successful + terminalFailed + timedOut + interrupted + finalInFlight`.
- Each key settles exactly once; an observation failure is not resent, and a
  turn that completes after the deadline stays `timedOut`.
- `deliveryFailed` is a subset of `terminalFailed`, not a new client terminal
  state: a same-turn `DONE_WITHOUT_CONTENT` whose durable evidence is complete
  (HTTP OK, no body, no first-text or completion time, matching `SENT` Outbox row,
  one `SUCCESS` turn metric, both messages persisted) is reported separately. It
  still occupies the submitted denominator and is never counted as successful, in
  throughput, or in successful-latency percentiles. Database success proves
  persistence only, never client delivery.
- A killed process, a leftover process or a missing ledger record invalidates
  the whole experiment rather than one row.

Database authority is checked in batch after the queues drain: a temporary key
table joined against this run's user prefix in the dedicated PostgreSQL instance
(never one query per turn). For every `(session_id, turn_id)` it requires one
USER message, a nonblank final ASSISTANT message with the completion marker,
exactly one `SUCCESS` row in `t_chat_turn_metric` (V40), and exactly one
`agent.run` row in `t_mq_outbox` in status `SENT` whose
`headers ->> 'x-idempotency-key'` equals `sessionId:turnId` (V9). Keys outside
the expected set also fail the run.

`SENT` alone does not prove consumption: it must be read together with the
`ChatEventProcessor` metric write and RabbitMQ consume/drain evidence. Before
any run, confirm the effective Outbox retention is at least one day and covers
the run (`chatagent.mq.outbox.cleanup-retention-days`, `application.yaml:303`
defaults to 7); after the smoke run, confirm the rows still exist. Premature
cleanup or a missing row rejects the run.

Missing rows, duplicates, `PARTIAL`/`BLOCKED`/`ERROR` outcomes, planner
direct-return turns, and any contradictory evidence cannot be re-labelled
successful; conflicting evidence makes the run unpublishable. Only aggregates and
sanitized differences leave this directory; raw identifiers stay local.

## Metrics and accounting (BP-05)

Injection is `constantConcurrentUsers(20).during(Duration.ofSeconds(300))` with
one isolated turn per virtual user: the injector refills on exit, so no user
loops internally and `atOnceUsers(20)` is not used. The measurement window
starts when the first injected virtual user enters the scenario, before
registration, never at the first POST or at backend start. The window is
`[0, 300000)` ms; the rehearsal reuses the same shape at 5 users for 60 seconds.
Record the first and last injection and the per-second active count to prove the
refill and the window length.

Sampling runs isolated from the request threads and cancels at shutdown.
`resources.json` carries per-second Hikari active/idle/pending/max from the
`capacity-test` `HikariPoolMXBean` whitelist snapshot, cumulative backend CPU,
logical processor count, JVM working set and system free memory; `queue.json`
keeps RabbitMQ `ready` and `unacknowledged` as separate columns, and
`observations.json` keeps the Redis permit set. A missing sample or a gap longer
than five seconds voids the run, and absent data is never reported as zero.
After injection stops, wait at most 30 seconds for in-flight turns, then at most
60 seconds until the main queues, delayed queue, dead-letter queue, pending
Outbox rows and permits read zero on three consecutive one-second samples.

The report gives, per run: submitted turns, each terminal state, the
`deliveryFailed` subset and the durable (database-verified) success count,
completion rate,
Gatling request KO, successful turns per second over the window (turns completed
and reconciled inside 300 seconds divided by 300, with `deliveryFailed` excluded),
completions landing after the
window, and nearest-rank P50/P95/P99 over successful samples for POST to HTTP
response, first visible text, and completion. Time to first text is the client
frame receipt time; it is not the model's first packet and not a screen paint.

`P95 > 3000 ms`, success `< 99%` or KO `>= 1%` is recorded as a performance miss.
It stays a separate category from corrupted evidence, and neither may be repaired
by changing a parameter and re-selecting a sample. Keep every attempt.

## Evidence status

[BASELINE_V4.md](BASELINE_V4.md) is the authority for the published v4 B0
baseline numbers and tracked index hashes. [BENCHMARK_RESULTS.md](BENCHMARK_RESULTS.md)
is historical v3 only. The old matrix is diagnostic only. Its publisher refuses
to rewrite the historical report or either tracked index. Keep the raw
artifacts until the client observations have been reconciled with database
and queue outcomes. The loopback contract alone cannot establish throughput,
end-to-end completion or production capacity.

Workload identity is enforced, not inferred. `schemaVersion` stays 1 and the
existing fields keep their meaning, while `workloadVersion` is the discriminator:
new runs must carry `single-turn-closed-v4`. The validators, the settlement
helpers and the publisher treat v4 on its own path, so a v4 report can never
overwrite the historical `BENCHMARK_RESULTS.md` or a legacy row. Older `v2`/`v3`
runs stay read-only in a separate history column: no backfill into v4, no mixed
aggregation, no re-activating a superseded number, and a mode that has not been
upgraded cannot mint a new official conclusion. `CAPACITY_RUN_INDEX.json` and
`ARTIFACT_RETENTION_INDEX.json` append while preserving prior entries, are written
UTF-8 without BOM with LF endings, and are hashed from the actual file bytes so a
checkout can recompute them and a repeated publication stays stable.

Limitations that stay attached to every figure from this harness:

- The `capacity-test` stub replaces only the model call. It bypasses real provider
  speed, `RoutingLLMService`, provider-direct SSE, first-packet fallback and
  circuit state, so nothing here is provider throughput, routing or resilience
  evidence (PK-013, PK-018).
- The load generator, backend and infrastructure are co-located on one Windows
  desktop, so absolute values describe this machine, not a deployment.
- Both limiter layers are off by default in this profile; a green run here is not
  limiter evidence, and the report must name the effective values and their source
  (PK-015, PK-019).
- `messages_ready = 0` with a nonzero `messages_unacknowledged` is not an idle
  system; the two are reported separately and reconciled against submitted and
  completed outcomes (PK-014).
- A rehearsal, a passing offline contract gate, or a single valid run is not a
  baseline. The formal B0 baseline is the three valid repetitions published in
  [BASELINE_V4.md](BASELINE_V4.md) with their median and range.
- Invalid or premature attempts (for example a health-gated start before the
  config snapshot and sampler existed, a resource window that could not be
  reconstructed, or a `COPY` settlement rejected on CRLF line endings) stay
  invalid in the denominator. The offline re-settlement that reconciled the
  rejected batch changed no classification, and no superseded attempt was deleted.

## Historical capacity protocol

- Calibration: 300 ms stub, B3, closed 5/10/20/40/60 users, pace 0, 60 seconds.
- B0–B3 comparison: 300 ms stub, closed 20 users, pace 0, 300 seconds, three
  runs per row. Some rows changed multiple settings together, so the results
  cannot isolate the effect of each change.
- Sensitivity: B3 with 1.2 s and 3 s stubs, same 20-user/300-second shape, three
  runs per latency.

`run-capacity-matrix.ps1` owns these values. Arbitrary overrides cannot enter
the accepted summary. Each injected virtual user executes one isolated turn;
the closed injection owns the held clock and allows only the current turn to
finish after injection stops.

See [BENCHMARK_RESULTS.md](BENCHMARK_RESULTS.md) for the historical v3
numbers, interpretation limits, and hashes for the tracked
`CAPACITY_RUN_INDEX.json` and `ARTIFACT_RETENTION_INDEX.json` evidence.
