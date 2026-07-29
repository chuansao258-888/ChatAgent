import assert from "node:assert/strict";
import { test } from "node:test";
import {
  COMPLETION_TOKEN_CEILING,
  INPUTS,
  MAX_APPLICATION_CALLS,
  MAX_REQUESTS,
  USER_FIXTURE_SOFT_DELETE_SQL,
  buildReport,
  buildSchedule,
  classifyCampaign,
  classifyS1,
  classifyS2,
  correlateAttempt,
  deriveCampaignEvidence,
  runFixtureLifecycle,
  scheduleContract,
  validateProviderEndpoint,
  validateInvocationArguments,
  validateSanitizedArtifact,
} from "./run-pos-phase2.mjs";

const shapeLine = "Turn route structural shape: taskCount=1, operationCounts={QA=1, ACT=0}, "
  + "evidenceSourceCounts={KNOWLEDGE_BASE=0, SESSION_FILE=0, WEB=0, UNKNOWN=0}, "
  + "evidenceRequestCount=0, missingDimensionCount=0, nodeCount=3";

test("freezes the five-by-five Latin schedule and accepted budget", () => {
  const contract = scheduleContract();

  assert.equal(contract.schedule.length, MAX_REQUESTS);
  assert.equal(contract.plannerCallCeiling, 25);
  assert.equal(contract.binderCallCeiling, 25);
  assert.equal(contract.applicationCallCeiling, MAX_APPLICATION_CALLS);
  assert.equal(contract.completionTokenCeiling, COMPLETION_TOKEN_CEILING);
  assert.equal(new Set(contract.schedule.map((row) => row.sampleId)).size, 25);
  for (let round = 1; round <= 5; round += 1) {
    const rows = contract.schedule.filter((row) => row.round === round);
    assert.deepEqual(new Set(rows.map((row) => row.inputId)), new Set(INPUTS.map((input) => input.id)));
    assert.deepEqual(rows.map((row) => row.ordinal), [1, 2, 3, 4, 5]);
  }
});

test("refuses retries, continuation, resume, and schedule overrides", () => {
  assert.equal(validateInvocationArguments([]), true);
  assert.equal(validateInvocationArguments(["--validate-only"]), true);
  for (const argument of ["--resume", "--continue", "--retries=1", "--requests=30"]) {
    assert.throws(() => validateInvocationArguments([argument]), /does not support/);
  }
});

test("soft-deletes the generated user with the production account-removal semantics", () => {
  assert.match(USER_FIXTURE_SOFT_DELETE_SQL, /SET\s+deleted\s*=\s*TRUE/i);
  assert.match(USER_FIXTURE_SOFT_DELETE_SQL, /status\s*=\s*'DISABLED'/i);
  assert.match(USER_FIXTURE_SOFT_DELETE_SQL, /WHERE\s+username\s*=\s*\$1\s+AND\s+deleted\s*=\s*FALSE/i);
  assert.doesNotMatch(USER_FIXTURE_SOFT_DELETE_SQL, /DELETE\s+FROM\s+t_user/i);
});

test("correlates exactly one planner shape", () => {
  assert.deepEqual(correlateAttempt(`${shapeLine}\n`, successfulHttp()), {
    outcome: "PLANNER_SHAPE",
    plannerShape: {
      taskCount: 1,
      operationCounts: { QA: 1, ACT: 0 },
      evidenceSourceCounts: { KNOWLEDGE_BASE: 0, SESSION_FILE: 0, WEB: 0, UNKNOWN: 0 },
      evidenceRequestCount: 0,
      missingDimensionCount: 0,
    },
  });
});

test("correlates one typed planner failure", () => {
  assert.deepEqual(
    correlateAttempt(
      "Turn task planning failed: failure=INVALID_SCHEMA, stage=MISSING_DIMENSION_ENUM\n",
      successfulHttp(),
    ),
    { outcome: "PLANNER_FAILURE", failure: "INVALID_SCHEMA", stage: "MISSING_DIMENSION_ENUM" },
  );
});

test("fails correlation closed for zero, duplicate, and conflicting terminal events", () => {
  assert.equal(correlateAttempt("", successfulHttp()).outcome, "CORRELATION_FAILURE");
  assert.equal(correlateAttempt(`${shapeLine}\n${shapeLine}\n`, successfulHttp()).outcome,
    "CORRELATION_FAILURE");
  assert.equal(correlateAttempt(
    `${shapeLine}\nTurn task planning failed: failure=PROVIDER_FAILURE, stage=PROVIDER_CALL\n`,
    successfulHttp(),
  ).outcome, "CORRELATION_FAILURE");
});

test("keeps auth, limiter, transport, and timeout outcomes distinct", () => {
  assert.equal(correlateAttempt("", { status: 429, ok: false, kind: "RESPONSE" }).outcome,
    "LIMITER_REJECTION");
  assert.equal(correlateAttempt("", { status: 401, ok: false, kind: "RESPONSE" }).outcome,
    "AUTH_FAILURE");
  assert.equal(correlateAttempt("", { status: null, ok: false, kind: "TRANSPORT_FAILURE" }).outcome,
    "HTTP_FAILURE");
  assert.equal(correlateAttempt("", { status: null, ok: false, kind: "TIMEOUT" }).outcome,
    "HTTP_FAILURE");
});

test("S1 row 1 rejects integrity failures, short ledgers, and fewer than four classifiable rows", () => {
  const integrity = baseAttempts();
  integrity[0] = { ...integrity[0], outcome: "CORRELATION_FAILURE", plannerShape: undefined };
  assert.equal(classifyS1(integrity).value, "UNRESOLVED");
  assert.equal(classifyS1(baseAttempts().slice(0, 24)).value, "UNRESOLVED");
  const insufficient = baseAttempts();
  for (const index of tracerIndexes().slice(0, 2)) {
    insufficient[index] = { ...insufficient[index], outcome: "PLANNER_FAILURE", plannerShape: undefined };
  }
  assert.equal(classifyS1(insufficient).value, "UNRESOLVED");
});

test("S1 rows 2 through 6 are mechanically decidable in priority order", () => {
  const both = baseAttempts();
  both[explicitKbIndexes()[0]].plannerShape.evidenceRequestCount = 2;
  both[explicitKbIndexes()[1]].plannerShape.missingDimensionCount = 1;
  assert.equal(classifyS1(both).value, "UNSTABLE_BOTH");

  const evidence = baseAttempts();
  evidence[explicitKbIndexes()[0]].plannerShape.evidenceRequestCount = 2;
  assert.equal(classifyS1(evidence).value, "UNSTABLE_EVIDENCE_REQUESTS");

  const missing = baseAttempts();
  missing[tracerIndexes()[0]].plannerShape.missingDimensionCount = 1;
  assert.equal(classifyS1(missing).value, "UNSTABLE_MISSING_DIMENSIONS");

  const other = baseAttempts();
  other[tracerIndexes()[0]].plannerShape.taskCount = 2;
  assert.equal(classifyS1(other).value, "UNRESOLVED");
  assert.equal(classifyS1(other).reason, "OTHER_SHAPE_VARIATION");

  assert.equal(classifyS1(baseAttempts()).value, "STABLE");
});

test("no-source evidence is an S1 evidence violation even when repeated consistently", () => {
  const attempts = baseAttempts();
  for (const index of tracerIndexes()) attempts[index].plannerShape.evidenceRequestCount = 1;
  assert.equal(classifyS1(attempts).value, "UNSTABLE_EVIDENCE_REQUESTS");
});

test("one planner failure remains in the denominator while four shapes stay classifiable", () => {
  const attempts = baseAttempts();
  attempts[tracerIndexes()[0]] = {
    ...attempts[tracerIndexes()[0]],
    outcome: "PLANNER_FAILURE",
    plannerShape: undefined,
  };
  const s1 = classifyS1(attempts);
  const report = buildReport(attempts, { s1, s2: classifyS2(attempts, s1.value) });
  assert.equal(s1.value, "STABLE");
  assert.equal(report.scheduled, 25);
  assert.equal(report.retained, 25);
  assert.equal(report.outcomeCounts.PLANNER_FAILURE, 1);
  assert.equal(report.s2.value, "UNRESOLVED");
});

test("S2 row 1 inherits S1 unresolved and minimum-denominator failures", () => {
  const attempts = baseAttempts();
  attempts[tracerIndexes()[0]].plannerShape.taskCount = 2;
  const campaign = classifyCampaign(attempts);
  assert.equal(campaign.s1.value, "UNRESOLVED");
  assert.equal(campaign.s2.value, "UNRESOLVED");
});

test("S2 row 2 reports any incompatible tracer shape", () => {
  const attempts = baseAttempts();
  attempts[tracerIndexes()[0]].plannerShape.missingDimensionCount = 1;
  const s1 = classifyS1(attempts);
  const s2 = classifyS2(attempts, s1.value);
  assert.equal(s1.value, "UNSTABLE_MISSING_DIMENSIONS");
  assert.equal(s2.value, "GATE_UNSOUND_PLANNER_DEPENDENT");
  assert.equal(s2.gateCompatible, 4);
});

test("S2 row 3 reports all five compatible tracer shapes as gate sound", () => {
  const campaign = classifyCampaign(baseAttempts());
  assert.equal(campaign.s1.value, "STABLE");
  assert.equal(campaign.s2.value, "GATE_SOUND");
  assert.equal(campaign.s2.gateCompatible, 5);
});

test("S2 row 4 keeps four compatible shapes plus one planner failure unresolved", () => {
  const attempts = baseAttempts();
  attempts[tracerIndexes()[0]] = {
    ...attempts[tracerIndexes()[0]],
    outcome: "PLANNER_FAILURE",
    plannerShape: undefined,
  };
  const s1 = classifyS1(attempts);
  const s2 = classifyS2(attempts, s1.value);
  assert.equal(s1.value, "STABLE");
  assert.equal(s2.value, "UNRESOLVED");
  assert.equal(s2.gateCompatible, 4);
  assert.equal(s2.classifiable, 4);
});

test("all seven outcomes remain present in the scheduled denominator", () => {
  const outcomes = [
    "PLANNER_SHAPE",
    "PLANNER_FAILURE",
    "LIMITER_REJECTION",
    "AUTH_FAILURE",
    "HTTP_FAILURE",
    "CORRELATION_FAILURE",
    "INFRA_FAILURE",
  ];
  const attempts = baseAttempts();
  outcomes.forEach((outcome, index) => {
    attempts[index] = {
      ...attempts[index],
      outcome,
      plannerShape: outcome === "PLANNER_SHAPE" ? attempts[index].plannerShape : undefined,
    };
  });
  const classifications = classifyCampaign(attempts);
  const report = buildReport(attempts, classifications);
  assert.equal(report.retained, 25);
  assert.equal(report.outcomeCounts.PLANNER_SHAPE, 19);
  outcomes.slice(1).forEach((outcome) => assert.equal(report.outcomeCounts[outcome], 1));
  assert.equal(classifications.s1.value, "UNRESOLVED");
  assert.equal(classifications.s2.value, "UNRESOLVED");
});

test("post-sampling teardown failure preserves attempts and only invalidates the campaign", () => {
  const attempts = baseAttempts();
  attempts[attempts.length - 1].plannerShape.evidenceRequestCount = 1;
  const original = structuredClone(attempts);
  const legacyAttributed = structuredClone(attempts);
  legacyAttributed[legacyAttributed.length - 1] = {
    ...legacyAttributed[legacyAttributed.length - 1],
    outcome: "INFRA_FAILURE",
    infrastructureFailure: "FIXTURE_CLEANUP_FAILED",
  };

  const first = deriveCampaignEvidence(attempts, "FIXTURE_CLEANUP_FAILED");
  const second = deriveCampaignEvidence(legacyAttributed, "FIXTURE_CLEANUP_FAILED");

  assert.deepEqual(attempts, original);
  assert.deepEqual(first, second);
  assert.equal(first.report.outcomeCounts.PLANNER_SHAPE, 25);
  assert.equal(first.report.outcomeCounts.INFRA_FAILURE, 0);
  assert.equal(first.report.noSourceRule.violations, 1);
  assert.equal(first.report.noSourceRule.classifiable, 15);
  assert.deepEqual(first.classifications.s1, {
    value: "UNRESOLVED",
    reason: "MEASUREMENT_PATH_INTEGRITY_FAILURE",
  });
  assert.equal(first.classifications.s2.value, "UNRESOLVED");
});

test("attempt-local infrastructure failure remains an attempt outcome", () => {
  const attempts = baseAttempts();
  attempts[0] = {
    ...attempts[0],
    outcome: "INFRA_FAILURE",
    infrastructureFailure: "BACKEND_DIED_DURING_ATTEMPT",
    plannerShape: undefined,
  };

  const evidence = deriveCampaignEvidence(attempts, null);

  assert.equal(evidence.report.outcomeCounts.INFRA_FAILURE, 1);
  assert.equal(evidence.report.outcomeCounts.PLANNER_SHAPE, 24);
  assert.equal(evidence.classifications.s1.value, "UNRESOLVED");
});

test("endpoint precondition accepts public HTTPS and refuses overrides or private resolution", () => {
  assert.deepEqual(validateProviderEndpoint({
    providerUrl: "https://provider.example/v1",
    resolvedAddresses: [{ address: "8.8.8.8" }],
  }), { providerHost: "provider.example" });
  assert.throws(() => validateProviderEndpoint({
    providerUrl: "https://provider.example/v1",
    environment: { SPRING_AI_DEEPSEEK_BASE_URL: "https://override.example" },
    resolvedAddresses: [{ address: "8.8.8.8" }],
  }), /override/);
  assert.throws(() => validateProviderEndpoint({
    providerUrl: "https://provider.example/v1",
    launchArgs: ["--spring.ai.deepseek.base-url=https://override.example"],
    resolvedAddresses: [{ address: "8.8.8.8" }],
  }), /override/);
  for (const address of ["127.0.0.1", "10.0.0.4", "172.16.0.1", "192.168.1.2", "::1", "fd00::1"] ) {
    assert.throws(() => validateProviderEndpoint({
      providerUrl: "https://provider.example/v1",
      resolvedAddresses: [{ address }],
    }), /loopback or private/);
  }
});

test("privacy schema permits host-only evidence and rejects raw or secret-bearing fields", () => {
  const safe = {
    effectiveProviderHost: "api.deepseek.com",
    inputHash: "ABC123",
    completionTokenCeiling: 89_600,
  };
  assert.equal(validateSanitizedArtifact(safe, ["PRIVATE_SECRET"]), true);
  assert.throws(() => validateSanitizedArtifact({ ...safe, endpointPath: "/v1/chat" }),
    /Forbidden artifact field/);
  assert.throws(() => validateSanitizedArtifact({ ...safe, note: "PRIVATE_SECRET" }, ["PRIVATE_SECRET"]),
    /private value/);
});

test("fixture cleanup is attempted on success, request failure, classification failure, and interruption", async () => {
  for (const failAt of [null, "request", "classification", "interruption"]) {
    const calls = [];
    const fixture = { accessToken: "PRIVATE_TOKEN", username: "PRIVATE_USER" };
    let thrown = false;
    try {
      await runFixtureLifecycle({
        create: async () => {
          calls.push("create");
          return fixture;
        },
        verify: async (actual) => {
          calls.push("verify");
          assert.equal(actual, fixture);
        },
        execute: async () => {
          calls.push("execute");
          if (failAt) throw new Error(failAt);
          return { outcome: "DONE" };
        },
        cleanup: async (actual) => {
          calls.push("cleanup");
          assert.equal(actual, fixture);
        },
      });
    } catch {
      thrown = true;
    }
    assert.deepEqual(calls, ["create", "verify", "execute", "cleanup"]);
    assert.equal(thrown, failAt !== null);
  }
});

function baseAttempts() {
  return buildSchedule().map((row) => ({
    ...row,
    outcome: "PLANNER_SHAPE",
    plannerShape: shapeFor(row.inputId),
  }));
}

function shapeFor(inputId) {
  const input = INPUTS.find((candidate) => candidate.id === inputId);
  const sourceCounts = { KNOWLEDGE_BASE: 0, SESSION_FILE: 0, WEB: 0, UNKNOWN: 0 };
  if (input.explicitSource) sourceCounts[input.explicitSource] = 1;
  return {
    taskCount: 1,
    operationCounts: { QA: 1, ACT: 0 },
    evidenceSourceCounts: sourceCounts,
    evidenceRequestCount: input.explicitSource ? 1 : 0,
    missingDimensionCount: 0,
  };
}

function tracerIndexes() {
  return buildSchedule().map((row, index) => row.inputId === "POS-I01-TRACER" ? index : -1)
    .filter((index) => index >= 0);
}

function explicitKbIndexes() {
  return buildSchedule().map((row, index) => row.inputId === "POS-I02-KB" ? index : -1)
    .filter((index) => index >= 0);
}

function successfulHttp() {
  return { status: 200, ok: true, kind: "RESPONSE" };
}
