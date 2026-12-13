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

Look for `HARNESS_CONTRACT_PASS` and `[BP-02-SSE-CONTRACT] FINAL count=12 verdict=PASS`.
The client drains buffered events immediately after POST and every 20 ms while
waiting. It uses receipt timestamps for the first assistant text and completion.
A normal capacity turn requires nonblank text before a matching `AI_DONE`
with `done=true`. A terminal event without a turn ID, a same-turn error or
rollback, a malformed envelope, or a duplicate completion in the observed
frames invalidates the sample. The client also rejects a batch or cumulative
count of 256 frames or more. Late and foreign events cannot establish success.

## Runner safety

Live diagnostics require the dedicated [load-test Compose stack](../../../docker/README.md#load-test-stack).
The scripts check the local Docker engine, project, service, image, loopback
port bindings and full container IDs. Fault tests interrupt this isolated Redis.
Keep the development stack stopped. Use a fresh PowerShell process for each
runner so its environment changes stay local. The runner imports only the
database, Redis, RabbitMQ and JWT credentials from the ignored local file.
Never publish raw logs, credentials, access tokens or request bodies.

The capacity profile uses the real task planner with a deterministic single QA
response. Its planning call adds delay separately from the simulated stream.
`BP_CAPACITY_CONFIG` reports the selected limits and timing parameters.
The Redis failure audit records policy checks and zero chat turns.

## Evidence status

The old matrix is diagnostic only. Its publisher refuses to rewrite the
[historical report](BENCHMARK_RESULTS.md) or either tracked index. Keep the raw
artifacts until the client observations have been reconciled with database
and queue outcomes. The loopback contract alone cannot establish throughput,
end-to-end completion or production capacity.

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
