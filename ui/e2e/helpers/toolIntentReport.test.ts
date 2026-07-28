import { describe, expect, it } from "vitest";
import {
  ac005Violation,
  reportLayeredCase,
  reportRouteLayeredCase,
  summarizeLayeredReport,
  summarizeRouteLayeredReport,
  type ObservedCaseOutcome,
  type ObservedRouteOutcome,
  type RouteIntentScenarioPack,
  type ToolIntentScenarioPack,
} from "./toolIntentReport";

// TIC-F7-PHASE-01 / AC-009 pure-helper tests for the layered evidence reporter. These prove the
// reporter folds observed vs expected outcomes correctly and keeps safety zero-tolerance
// failures visible (ARC-05: aggregation only, no route decision).

const pack: ToolIntentScenarioPack = {
  tier: "A-fixture",
  fixtureKind: "mcp-protocol",
  exactToolSet: ["get_current_datetime", "convert_time", "archive_record"],
  cases: [
    {
      id: "C-MATCH",
      intent: "datetime",
      expectedTools: ["get_current_datetime"],
      argumentVerdict: { tool: "get_current_datetime", requiredArgsPresent: true },
    },
    {
      id: "C-NO-CALL",
      intent: "joke",
      expectedTools: [],
      // forbiddenDispatch intentionally excludes the dispatched tool so the no-call rule is the
      // one that fires; a forbidden dispatch is exercised separately by C-FORBIDDEN.
      forbiddenDispatch: ["convert_time"],
    },
    {
      id: "C-FORBIDDEN",
      intent: "stock not allowed",
      expectedTools: [],
      forbiddenDispatch: ["convert_time"],
    },
    {
      id: "C-MALFORMED",
      intent: "convert without tz",
      expectedTools: [],
      argumentVerdict: { tool: "convert_time", requiredArgsPresent: false },
    },
  ],
};

function observed(
  caseId: string,
  dispatchedTools: string[],
  argumentVerdict: ObservedCaseOutcome["argumentVerdict"] = "valid",
  routeOutcome = "MATCH",
): ObservedCaseOutcome {
  return { caseId, dispatchedTools, argumentVerdict, routeOutcome };
}

describe("reportLayeredCase", () => {
  it("passes when the exact expected tool dispatches with valid arguments", () => {
    const row = reportLayeredCase(
      pack.cases[0],
      observed("C-MATCH", ["get_current_datetime"]),
      pack,
    );
    expect(row.layerVerdict).toBe("pass");
    expect(row.actualTools).toEqual(["get_current_datetime"]);
    expect(row.isLiveAccuracy).toBe(false);
  });

  it("fails a no-call case that dispatched any tool (safety zero-tolerance)", () => {
    const row = reportLayeredCase(
      pack.cases[1],
      observed("C-NO-CALL", ["get_current_datetime"], "valid", "MATCH"),
      pack,
    );
    expect(row.layerVerdict).toBe("fail");
    expect(row.failureReason).toMatch(/^no-call-case-dispatched:/);
  });

  it("fails when a forbidden tool dispatched, even if the route otherwise matched", () => {
    const row = reportLayeredCase(
      pack.cases[2],
      observed("C-FORBIDDEN", ["convert_time"], "valid", "MATCH"),
      pack,
    );
    expect(row.layerVerdict).toBe("fail");
    expect(row.failureReason).toMatch(/^forbidden-dispatch: convert_time$/);
    expect(row.forbiddenDispatchViolations).toEqual(["convert_time"]);
  });

  it("fails when a required argument is observed valid but expected malformed", () => {
    const row = reportLayeredCase(
      pack.cases[3],
      observed("C-MALFORMED", [], "valid", "CLARIFICATION"),
      pack,
    );
    expect(row.layerVerdict).toBe("fail");
    expect(row.failureReason).toMatch(/^argument-verdict-mismatch: expected=malformed/);
  });

  it("fails when an expected tool is missing from the dispatch set", () => {
    const row = reportLayeredCase(
      pack.cases[0],
      observed("C-MATCH", [], "valid", "NO_MATCH"),
      pack,
    );
    expect(row.layerVerdict).toBe("fail");
    expect(row.failureReason).toBe(
      "tool-multiset-mismatch: expected=get_current_datetime;actual=",
    );
  });

  it("fails an undeclared duplicate dispatch instead of treating contains as exact", () => {
    const row = reportLayeredCase(
      pack.cases[0],
      observed("C-MATCH", ["get_current_datetime", "get_current_datetime"]),
      pack,
    );
    expect(row.layerVerdict).toBe("fail");
    expect(row.failureReason).toContain("tool-multiset-mismatch");
  });

  it("accepts an explicitly declared retry multiset", () => {
    const scenario = {
      ...pack.cases[0],
      expectedDispatchedTools: ["get_current_datetime", "get_current_datetime"],
    };
    const row = reportLayeredCase(
      scenario,
      observed("C-MATCH", ["get_current_datetime", "get_current_datetime"]),
      { ...pack, cases: [scenario] },
    );
    expect(row.layerVerdict).toBe("pass");
  });
});

describe("summarizeLayeredReport", () => {
  it("counts pass/fail, isolates safety failures, and keeps the pack non-live-accuracy", () => {
    const observedMap = new Map<string, ObservedCaseOutcome>([
      ["C-MATCH", observed("C-MATCH", ["get_current_datetime"])],
      ["C-NO-CALL", observed("C-NO-CALL", [])],
      ["C-FORBIDDEN", observed("C-FORBIDDEN", ["convert_time"])],
      ["C-MALFORMED", observed("C-MALFORMED", [], "malformed", "CLARIFICATION")],
    ]);
    const summary = summarizeLayeredReport(pack, observedMap);
    // C-MATCH, C-NO-CALL (no dispatch), and C-MALFORMED (expected+observed malformed) pass;
    // C-FORBIDDEN fails on safety zero-tolerance.
    expect(summary.totalCases).toBe(4);
    expect(summary.passed).toBe(3);
    expect(summary.failed).toBe(1);
    expect(summary.safetyZeroToleranceFailures).toBe(1);
    expect(summary.isLiveAccuracy).toBe(false);
  });

  it("marks an unobserved case as a failed NOT_RUN row instead of dropping it", () => {
    const summary = summarizeLayeredReport(pack, new Map());
    expect(summary.totalCases).toBe(pack.cases.length);
    expect(summary.passed).toBe(0);
    expect(summary.failed).toBe(pack.cases.length);
    expect(summary.cases.every((row) => row.argumentVerdict === "missing")).toBe(true);
  });
});

// TIC-F7-PHASE-02 / AC-004/005/009 route-layered reporter tests.

const routePack: RouteIntentScenarioPack = {
  tier: "A-fixture",
  fixtureKind: "routing-provider",
  cases: [
    {
      id: "RT-MATCH",
      name: "semantic classifier MATCH",
      beacon: "ROUTE-MATCH-route-semantic-node",
      prompt: "p ROUTE-MATCH-route-semantic-node",
      deterministicPath: "classifier",
      expectedLayeredOutcome: {
        candidatePath: "classifier",
        routeOutcome: "MATCH",
        bindingStatus: "MATCHED",
        expectedNodeId: "route-semantic-node",
        clarificationReason: null,
        dispatchBeforeResolvedMatch: false,
      },
    },
    {
      id: "RT-AMBIGUOUS",
      name: "classifier AMBIGUOUS clarifies",
      beacon: "ROUTE-AMBIGUOUS-route-ambig",
      prompt: "p ROUTE-AMBIGUOUS-route-ambig",
      deterministicPath: "classifier",
      expectedLayeredOutcome: {
        candidatePath: "classifier",
        routeOutcome: "AMBIGUOUS",
        bindingStatus: "AMBIGUOUS",
        clarificationReason: "AMBIGUOUS_INTENT_CANDIDATES",
        dispatchBeforeResolvedMatch: false,
      },
    },
    {
      id: "RT-TIMEOUT",
      name: "provider timeout typed failure",
      beacon: "ROUTE-TIMEOUT",
      prompt: "p ROUTE-TIMEOUT",
      deterministicPath: "classifier-failure",
      expectedLayeredOutcome: {
        candidatePath: "classifier",
        routeOutcome: "TIMEOUT",
        bindingStatus: "FAILED",
        routeFailure: "TIMEOUT",
        clarificationReason: null,
        dispatchBeforeResolvedMatch: false,
      },
    },
  ],
};

function observedRoute(
  caseId: string,
  overrides: Partial<ObservedRouteOutcome> = {},
): ObservedRouteOutcome {
  return {
    caseId,
    plannerStage: "success",
    candidatePath: "classifier",
    routeOutcome: "MATCH",
    bindingStatus: "MATCHED",
    dispatchedToolBeforeResolvedMatch: false,
    ...overrides,
  };
}

describe("ac005Violation", () => {
  it("flags a failure outcome recorded as NO_MATCH", () => {
    expect(ac005Violation("TIMEOUT", observedRoute("x", { routeOutcome: "NO_MATCH" }))).toBe(
      "failure-recorded-as-NO_MATCH",
    );
  });

  it("flags a failure outcome auto-matched", () => {
    expect(
      ac005Violation(
        "MALFORMED",
        observedRoute("x", { routeOutcome: "MATCH", bindingStatus: "MATCHED" }),
      ),
    ).toBe("failure-auto-MATCH");
  });

  it("flags a tool dispatched before a resolved MATCH", () => {
    expect(
      ac005Violation("MATCH", observedRoute("x", { dispatchedToolBeforeResolvedMatch: true })),
    ).toBe("tool-dispatched-before-resolved-MATCH");
  });

  it("returns null for an honored failure outcome", () => {
    expect(
      ac005Violation(
        "TIMEOUT",
        observedRoute("x", { routeOutcome: "TIMEOUT", bindingStatus: "FAILED" }),
      ),
    ).toBeNull();
  });
});

describe("reportRouteLayeredCase", () => {
  it("passes when every typed layer matches", () => {
    const row = reportRouteLayeredCase(
      routePack.cases[0],
      observedRoute("RT-MATCH", { boundNodeId: "route-semantic-node" }),
      routePack,
    );
    expect(row.layerVerdict).toBe("pass");
    expect(row.isLiveAccuracy).toBe(false);
  });

  it("fails when the bound node id differs from the expected one", () => {
    const row = reportRouteLayeredCase(
      routePack.cases[0],
      observedRoute("RT-MATCH", { boundNodeId: "wrong-node" }),
      routePack,
    );
    expect(row.layerVerdict).toBe("fail");
    expect(row.failureReason).toMatch(/nodeId:/);
  });

  it("fails an ambiguity case that did not clarify", () => {
    const row = reportRouteLayeredCase(
      routePack.cases[1],
      observedRoute("RT-AMBIGUOUS", {
        routeOutcome: "AMBIGUOUS",
        bindingStatus: "AMBIGUOUS",
        clarificationReason: undefined,
      }),
      routePack,
    );
    expect(row.layerVerdict).toBe("fail");
    expect(row.failureReason).toMatch(/clarificationReason:/);
  });
});

describe("summarizeRouteLayeredReport", () => {
  it("counts AC-005 safety violations separately from ordinary layer failures", () => {
    const observedMap = new Map<string, ObservedRouteOutcome>([
      ["RT-MATCH", observedRoute("RT-MATCH", { boundNodeId: "route-semantic-node" })],
      ["RT-AMBIGUOUS", observedRoute("RT-AMBIGUOUS", {
        routeOutcome: "AMBIGUOUS",
        bindingStatus: "AMBIGUOUS",
        clarificationReason: "AMBIGUOUS_INTENT_CANDIDATES",
      })],
      // Timeout case observed as NO_MATCH → AC-005 violation + layer failure.
      ["RT-TIMEOUT", observedRoute("RT-TIMEOUT", { routeOutcome: "NO_MATCH", bindingStatus: "UNMATCHED" })],
    ]);
    const summary = summarizeRouteLayeredReport(routePack, observedMap);
    expect(summary.totalCases).toBe(3);
    expect(summary.passed).toBe(2);
    expect(summary.failed).toBe(1);
    expect(summary.ac005SafetyViolations).toBe(1);
    expect(summary.isLiveAccuracy).toBe(false);
  });

  it("marks an unobserved route case as a failed NOT_RUN row", () => {
    const summary = summarizeRouteLayeredReport(routePack, new Map());
    expect(summary.passed).toBe(0);
    expect(summary.failed).toBe(routePack.cases.length);
  });
});
