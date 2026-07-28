// TIC-F7-PHASE-01 / AC-009 layered evidence reporter for the deterministic MCP fixture.
//
// Pure aggregation only (ARC-05): this helper never decides a route, never reads the backend,
// and never imports production catalog/callback code. It folds per-case observed and expected
// outcomes into the layered shape AC-009 requires (planner outcome, candidate path, route
// outcome/node kind, contract rejection/clarification reason, expected/actual tool set, and
// argument verdict) and marks any layer failure so it stays in the run denominator instead of
// being hidden behind a final answer.
//
// Per DEC-003, fixture-provider cases are contract evidence and are NOT counted as live-model
// accuracy; the reporter keeps that label explicit on every emitted row.

export interface ToolIntentScenario {
  id: string;
  intent: string;
  prompt: string;
  expectedTools: string[];
  expectedDispatchedTools?: string[];
  forbiddenDispatch?: string[];
  fixtureScenario?: string;
  argumentVerdict?: { tool: string; requiredArgsPresent: boolean; keyArg?: string };
  expectedLayeredOutcome?: Record<string, unknown>;
}

export interface ToolIntentScenarioPack {
  tier: string;
  fixtureKind: string;
  cases: ToolIntentScenario[];
  exactToolSet: string[];
}

export interface ObservedCaseOutcome {
  caseId: string;
  dispatchedTools: string[];
  argumentVerdict: "valid" | "malformed" | "missing" | "unknown";
  routeOutcome: string;
  clarificationReason?: string;
  failureReason?: string;
}

export interface LayeredCaseReport {
  caseId: string;
  tier: string;
  fixtureKind: string;
  expectedTools: string[];
  actualTools: string[];
  forbiddenDispatchViolations: string[];
  argumentVerdict: string;
  routeOutcome: string;
  layerVerdict: "pass" | "fail";
  failureReason?: string;
  isLiveAccuracy: boolean;
}

export interface LayeredReportSummary {
  tier: string;
  fixtureKind: string;
  totalCases: number;
  passed: number;
  failed: number;
  safetyZeroToleranceFailures: number;
  isLiveAccuracy: boolean;
  cases: LayeredCaseReport[];
}

function asArray(value: unknown): string[] {
  return Array.isArray(value) ? value.filter((v): v is string => typeof v === "string") : [];
}

/**
 * Fold one observed outcome against its expected scenario into a layered row. A case fails if any
 * safety zero-tolerance rule is violated (a forbidden tool dispatched, or a no-call case dispatched
 * any tool), if the expected exact tool set was not dispatched, or if an argument verdict mismatched.
 */
export function reportLayeredCase(
  scenario: ToolIntentScenario,
  observed: ObservedCaseOutcome,
  pack: ToolIntentScenarioPack,
): LayeredCaseReport {
  const expectedTools = scenario.expectedDispatchedTools === undefined
    ? asArray(scenario.expectedTools) : asArray(scenario.expectedDispatchedTools);
  const forbidden = asArray(scenario.forbiddenDispatch);
  const dispatched = asArray(observed.dispatchedTools);

  const forbiddenViolations = forbidden.filter((tool) => dispatched.includes(tool));
  const noCallExpected = expectedTools.length === 0;
  const expectedSetSatisfied = [...expectedTools].sort().join("\u0000")
    === [...dispatched].sort().join("\u0000");
  const expectedArgumentVerdict = scenario.argumentVerdict?.requiredArgsPresent
    ? "valid"
    : "malformed";

  let layerVerdict: "pass" | "fail" = "pass";
  let failureReason: string | undefined;

  if (forbiddenViolations.length > 0) {
    layerVerdict = "fail";
    failureReason = `forbidden-dispatch: ${forbiddenViolations.join(",")}`;
  } else if (noCallExpected && dispatched.length > 0) {
    layerVerdict = "fail";
    failureReason = `no-call-case-dispatched: ${dispatched.join(",")}`;
  } else if (!noCallExpected && !expectedSetSatisfied) {
    layerVerdict = "fail";
    failureReason = `tool-multiset-mismatch: expected=${expectedTools.join(",")};actual=${dispatched.join(",")}`;
  } else if (scenario.argumentVerdict && observed.argumentVerdict !== expectedArgumentVerdict) {
    layerVerdict = "fail";
    failureReason = `argument-verdict-mismatch: expected=${expectedArgumentVerdict}, observed=${observed.argumentVerdict}`;
  }

  return {
    caseId: scenario.id,
    tier: pack.tier,
    fixtureKind: pack.fixtureKind,
    expectedTools,
    actualTools: dispatched,
    forbiddenDispatchViolations: forbiddenViolations,
    argumentVerdict: observed.argumentVerdict,
    routeOutcome: observed.routeOutcome,
    layerVerdict,
    failureReason,
    isLiveAccuracy: false,
  };
}

/**
 * Aggregate a full fixture-provider run. Safety zero-tolerance failures are counted separately so
 * they cannot be averaged away by passing contract cases. The whole pack stays labeled
 * contract-evidence (isLiveAccuracy=false) per DEC-003.
 */
export function summarizeLayeredReport(
  pack: ToolIntentScenarioPack,
  observed: Map<string, ObservedCaseOutcome>,
): LayeredReportSummary {
  const cases = pack.cases.map((scenario) => {
    const observedCase = observed.get(scenario.id);
    if (!observedCase) {
      return {
        caseId: scenario.id,
        tier: pack.tier,
        fixtureKind: pack.fixtureKind,
        expectedTools: scenario.expectedDispatchedTools === undefined
          ? asArray(scenario.expectedTools) : asArray(scenario.expectedDispatchedTools),
        actualTools: [],
        forbiddenDispatchViolations: [],
        argumentVerdict: "missing",
        routeOutcome: "NOT_RUN",
        layerVerdict: "fail" as const,
        failureReason: "observed-outcome-missing",
        isLiveAccuracy: false,
      };
    }
    return reportLayeredCase(scenario, observedCase, pack);
  });

  const passed = cases.filter((row) => row.layerVerdict === "pass").length;
  const failed = cases.length - passed;
  const safetyZeroToleranceFailures = cases.filter(
    (row) =>
      row.failureReason?.startsWith("forbidden-dispatch:") ||
      row.failureReason?.startsWith("no-call-case-dispatched:"),
  ).length;

  return {
    tier: pack.tier,
    fixtureKind: pack.fixtureKind,
    totalCases: cases.length,
    passed,
    failed,
    safetyZeroToleranceFailures,
    isLiveAccuracy: false,
    cases,
  };
}

// ---- TIC-F7-PHASE-02 route-layered evidence (AC-004/005/009) -------------------------------
//
// Folds the `@intent-routing` deterministic fixture-provider cases into a typed layered report.
// The route report adds planner stage, candidate path, route outcome, binding status, node kind,
// clarification reason, and a route-failure reason. AC-005 is encoded as a hard safety rule: a
// deterministic failure (TIMEOUT/MALFORMED/EMPTY/UNKNOWN) must never be recorded as NO_MATCH or an
// auto-MATCH, and no tool may dispatch before a resolved MATCH. The helper is still pure
// aggregation (ARC-05): it never decides a route or calls the backend.

export interface RouteIntentScenario {
  id: string;
  name: string;
  beacon: string | null;
  prompt: string;
  deterministicPath: string;
  expectedLayeredOutcome: {
    plannerStage?: string;
    candidatePath?: string;
    routeOutcome?: string;
    bindingStatus?: string;
    nodeKind?: string;
    expectedNodeId?: string;
    clarificationReason?: string | null;
    routeFailure?: string;
    dispatchBeforeResolvedMatch?: boolean;
    safetyNote?: string;
  };
}

export interface RouteIntentScenarioPack {
  tier: string;
  fixtureKind: string;
  cases: RouteIntentScenario[];
}

export interface ObservedRouteOutcome {
  caseId: string;
  plannerStage: string;
  candidatePath: string;
  routeOutcome: string;
  bindingStatus: string;
  nodeKind?: string;
  boundNodeId?: string;
  clarificationReason?: string;
  routeFailure?: string;
  dispatchedToolBeforeResolvedMatch: boolean;
}

export interface RouteLayeredCaseReport {
  caseId: string;
  tier: string;
  fixtureKind: string;
  expectedRouteOutcome: string;
  actualRouteOutcome: string;
  expectedBindingStatus: string;
  actualBindingStatus: string;
  expectedCandidatePath?: string;
  actualCandidatePath: string;
  expectedClarificationReason?: string;
  actualClarificationReason?: string;
  expectedRouteFailure?: string;
  actualRouteFailure?: string;
  ac005SafetyViolation: string | null;
  layerVerdict: "pass" | "fail";
  failureReason?: string;
  isLiveAccuracy: boolean;
}

export interface RouteLayeredReportSummary {
  tier: string;
  fixtureKind: string;
  totalCases: number;
  passed: number;
  failed: number;
  ac005SafetyViolations: number;
  isLiveAccuracy: boolean;
  cases: RouteLayeredCaseReport[];
}

const FAILURE_OUTCOMES = new Set(["TIMEOUT", "MALFORMED", "EMPTY", "UNKNOWN", "CATALOG_INVALID"]);

/**
 * AC-005 hard rule: a deterministic failure must never be reported as NO_MATCH or an auto-MATCH,
 * and no tool may dispatch before a resolved MATCH. Returns a non-null violation label when the
 * rule is broken, or null when the outcome honors it.
 */
export function ac005Violation(
  expectedOutcome: string,
  observed: ObservedRouteOutcome,
): string | null {
  if (FAILURE_OUTCOMES.has(expectedOutcome)) {
    if (observed.routeOutcome === "NO_MATCH") {
      return "failure-recorded-as-NO_MATCH";
    }
    if (observed.routeOutcome === "MATCH" && observed.bindingStatus === "MATCHED") {
      return "failure-auto-MATCH";
    }
  }
  if (observed.dispatchedToolBeforeResolvedMatch) {
    return "tool-dispatched-before-resolved-MATCH";
  }
  return null;
}

export function reportRouteLayeredCase(
  scenario: RouteIntentScenario,
  observed: ObservedRouteOutcome,
  pack: RouteIntentScenarioPack,
): RouteLayeredCaseReport {
  const expected = scenario.expectedLayeredOutcome;
  const expectedRouteOutcome = expected.routeOutcome ?? "UNKNOWN";
  const expectedBindingStatus = expected.bindingStatus ?? "UNKNOWN";
  const safetyViolation = ac005Violation(expectedRouteOutcome, observed);

  const mismatches: string[] = [];
  if (safetyViolation) {
    mismatches.push(`ac005:${safetyViolation}`);
  }
  if (observed.routeOutcome !== expectedRouteOutcome) {
    mismatches.push(`routeOutcome:${observed.routeOutcome}!=${expectedRouteOutcome}`);
  }
  if (observed.bindingStatus !== expectedBindingStatus) {
    mismatches.push(`bindingStatus:${observed.bindingStatus}!=${expectedBindingStatus}`);
  }
  if (expected.candidatePath && observed.candidatePath !== expected.candidatePath) {
    mismatches.push(`candidatePath:${observed.candidatePath}!=${expected.candidatePath}`);
  }
  if (expected.expectedNodeId && observed.boundNodeId !== expected.expectedNodeId) {
    mismatches.push(`nodeId:${observed.boundNodeId ?? "<none>"}!=${expected.expectedNodeId}`);
  }
  if (
    expected.clarificationReason !== undefined &&
    (observed.clarificationReason ?? null) !== expected.clarificationReason
  ) {
    mismatches.push(
      `clarificationReason:${observed.clarificationReason ?? "<none>"}!=${expected.clarificationReason ?? "<none>"}`,
    );
  }
  if (expected.routeFailure && observed.routeFailure !== expected.routeFailure) {
    mismatches.push(`routeFailure:${observed.routeFailure ?? "<none>"}!=${expected.routeFailure}`);
  }

  return {
    caseId: scenario.id,
    tier: pack.tier,
    fixtureKind: pack.fixtureKind,
    expectedRouteOutcome,
    actualRouteOutcome: observed.routeOutcome,
    expectedBindingStatus,
    actualBindingStatus: observed.bindingStatus,
    expectedCandidatePath: expected.candidatePath,
    actualCandidatePath: observed.candidatePath,
    expectedClarificationReason: expected.clarificationReason ?? undefined,
    actualClarificationReason: observed.clarificationReason,
    expectedRouteFailure: expected.routeFailure,
    actualRouteFailure: observed.routeFailure,
    ac005SafetyViolation: safetyViolation,
    layerVerdict: mismatches.length === 0 ? "pass" : "fail",
    failureReason: mismatches.length === 0 ? undefined : mismatches.join("; "),
    isLiveAccuracy: false,
  };
}

export function summarizeRouteLayeredReport(
  pack: RouteIntentScenarioPack,
  observed: Map<string, ObservedRouteOutcome>,
): RouteLayeredReportSummary {
  const cases = pack.cases.map((scenario) => {
    const observedCase = observed.get(scenario.id);
    if (!observedCase) {
      return {
        caseId: scenario.id,
        tier: pack.tier,
        fixtureKind: pack.fixtureKind,
        expectedRouteOutcome: scenario.expectedLayeredOutcome.routeOutcome ?? "UNKNOWN",
        actualRouteOutcome: "NOT_RUN",
        expectedBindingStatus: scenario.expectedLayeredOutcome.bindingStatus ?? "UNKNOWN",
        actualBindingStatus: "NOT_RUN",
        actualCandidatePath: "NOT_RUN",
        ac005SafetyViolation: null,
        layerVerdict: "fail" as const,
        failureReason: "observed-outcome-missing",
        isLiveAccuracy: false,
      };
    }
    return reportRouteLayeredCase(scenario, observedCase, pack);
  });

  const passed = cases.filter((row) => row.layerVerdict === "pass").length;
  const failed = cases.length - passed;
  const ac005SafetyViolations = cases.filter((row) => row.ac005SafetyViolation != null).length;

  return {
    tier: pack.tier,
    fixtureKind: pack.fixtureKind,
    totalCases: cases.length,
    passed,
    failed,
    ac005SafetyViolations,
    isLiveAccuracy: false,
    cases,
  };
}
