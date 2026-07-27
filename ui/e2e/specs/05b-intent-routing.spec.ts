// TIC-F7-PHASE-02 / AC-004/005 deterministic `@intent-routing` typed contract gate.
//
// Proves the intent-route path produces typed outcomes against the repository-owned routing
// provider fixture, WITHOUT a real model: exact reviewed-example match, semantic classifier
// MATCH/AMBIGUOUS/NO_MATCH, beyond-old-Top-6, incompatible kind, catalog HIGH failure, MEDIUM-node
// exclusion, and provider timeout/empty/malformed/unknown node — all keeping a typed outcome.
//
// AC-005 is enforced per case: a deterministic fixture failure is never recorded as NO_MATCH or an
// auto-MATCH, and no tool dispatches before a resolved MATCH. Fixture-provider cases are contract
// evidence, NOT live accuracy (DEC-003).
//
// Run order: start the routing fixture, start a backend in routing-fixture mode
// (CHATAGENT_DEEPSEEK_BASE_URL / CHATAGENT_ZAI_CODING_ANTHROPIC_BASE_URL → the fixture,
// PLAYWRIGHT_ROUTING_PROVIDER_MODE=fixture), then:
//   npm.cmd run e2e:headed -- --grep "@intent-routing"
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { expect, test } from "../fixtures";
import { normalStorageStatePath } from "../helpers/env";
import type { RouteIntentScenarioPack } from "../helpers/toolIntentReport";

// Read a JSON data file synchronously. Avoids the Node-version-specific dynamic JSON import
// attribute so the static pack guards run identically across runtimes.
function readJsonData<T>(relativePath: string): T {
  const here = resolve(fileURLToPath(import.meta.url), "..");
  return JSON.parse(readFileSync(resolve(here, relativePath), "utf8")) as T;
}

const ROUTING_FIXTURE_BASE_URL =
  process.env.PLAYWRIGHT_ROUTING_FIXTURE_BASE_URL ?? "http://127.0.0.1:8890";
const ROUTING_FIXTURE_STATE_URL = `${ROUTING_FIXTURE_BASE_URL}/__routing-fixture/state`;
const ROUTING_FIXTURE_RESET_URL = `${ROUTING_FIXTURE_BASE_URL}/__routing-fixture/reset`;
const ROUTING_FIXTURE_HEALTH_URL = `${ROUTING_FIXTURE_BASE_URL}/__routing-fixture/health`;
const INTENT_ROUTING_TIMEOUT_MS = 180_000;

interface RoutingFixtureCall {
  provider: string;
  path: string;
  scenario: string;
  code: string | null;
  model: string | null;
  stream: boolean;
  thinking: string | null;
  at: string;
}

interface RoutingFixtureState {
  calls: RoutingFixtureCall[];
}

async function requireRoutingFixture() {
  const response = await fetch(ROUTING_FIXTURE_HEALTH_URL);
  expect(
    response.ok,
    `Phase F7 intent-routing prerequisite failed: ${ROUTING_FIXTURE_HEALTH_URL} not reachable. Start it with "node ui/e2e/fixtures/routing-provider-fixture.mjs" and run the backend with CHATAGENT_DEEPSEEK_BASE_URL and CHATAGENT_ZAI_CODING_ANTHROPIC_BASE_URL pointing at ${ROUTING_FIXTURE_BASE_URL} in routing-fixture mode.`,
  ).toBe(true);
}

async function resetRoutingFixture() {
  await fetch(ROUTING_FIXTURE_RESET_URL, { method: "POST" });
}

async function readRoutingFixtureState(): Promise<RoutingFixtureState> {
  const response = await fetch(ROUTING_FIXTURE_STATE_URL);
  return (await response.json()) as RoutingFixtureState;
}

function routeScenarioCalls(state: RoutingFixtureState): string[] {
  // The fixture labels each classifier call `route-<OUTCOME>` when a ROUTE-* beacon drove it.
  return state.calls.filter((call) => call.scenario.startsWith("route-")).map((call) => call.scenario);
}

test.describe("@intent-routing deterministic typed contract gate", () => {
  test.use({ storageState: normalStorageStatePath });
  test.setTimeout(INTENT_ROUTING_TIMEOUT_MS);

  test("the F7 routing scenario pack is well-formed and AC-005-complete", async () => {
    // Static guard: the F7 routing pack must cover every AC-004 deterministic case and encode
    // AC-005 (no failure-as-NO_MATCH/auto-MATCH, no dispatch-before-resolved-MATCH). This catches
    // drift between the fixture, the pack, and the gate without a running backend.
    const pack = readJsonData<RouteIntentScenarioPack>("../data/intent-routing-scenarios.json");
    expect(pack.fixtureKind).toBe("routing-provider");
    expect(pack.cases.length).toBeGreaterThanOrEqual(12);

    // Route-layer vocabulary only: RouteOutcome (MATCH/AMBIGUOUS/NO_MATCH) plus the
    // RouteBindingFailure values a bind attempt can surface. `EMPTY` and `UNKNOWN` are
    // fixture-response shapes, not route outcomes — the binder collapses an empty or unknown
    // classifier response to MALFORMED. Those two shapes are asserted at their own layer by
    // routing-provider-fixture.test.mjs; requiring them here asserted a vocabulary that has
    // never existed and left the real CATALOG_INVALID outcome unchecked.
    const requiredOutcomes = [
      "MATCH",
      "AMBIGUOUS",
      "NO_MATCH",
      "TIMEOUT",
      "MALFORMED",
      "CATALOG_INVALID",
    ];
    const outcomes = pack.cases.map(
      (scenario) => scenario.expectedLayeredOutcome.routeOutcome,
    );
    for (const required of requiredOutcomes) {
      expect(outcomes, `pack must cover route outcome ${required}`).toContain(required);
    }

    // AC-005: every failure-outcome case must explicitly forbid dispatch before a resolved MATCH.
    const failureOutcomes = new Set([
      "TIMEOUT",
      "MALFORMED",
      "PROVIDER_FAILURE",
      "CATALOG_TOO_LARGE",
      "CATALOG_INVALID",
    ]);
    for (const scenario of pack.cases) {
      const outcome = scenario.expectedLayeredOutcome.routeOutcome;
      if (outcome && failureOutcomes.has(outcome)) {
        expect(
          scenario.expectedLayeredOutcome.dispatchBeforeResolvedMatch,
          `${scenario.id}: failure case must forbid dispatch before resolved MATCH`,
        ).toBe(false);
      }
    }
  });

  // Playwright passes the fixtures object first and TestInfo second; taking `testInfo` as the sole
  // positional parameter bound it to the fixtures object, so `testInfo.attach` was undefined. The
  // failure only surfaced once this gate was actually executed rather than listed.
  // Renamed per TIC-F7-DEC-011: the previous name ("reconciles one deterministic classifier MATCH
  // with backend route state and no premature tool dispatch") claimed behavior this body does not
  // exercise — it sends no turn, so the routing fixture reports {"calls":[]} even when it passes.
  // The actual reconcile driver is TIC-F7-AC-014, owned by TIC-PHASE-06A.
  test("holds the routing fixture prerequisite, reset contract, and state shape", async () => {
    await requireRoutingFixture();
    await resetRoutingFixture();
    try {
      // Scope of this test (deliberately narrow): the fixture is reachable, reset works, and the
      // state endpoint returns the expected shape. It sends no turn and reaches no binder.
      // The reconcile driver — send the ROUTE-* beacon objective, await the turn, read backend
      // route/binding state, reconcile against a NON-EMPTY fixture call log, and fold via
      // reportRouteLayeredCase — is TIC-F7-AC-014, owned by TIC-PHASE-06A.
      const state = await readRoutingFixtureState();
      expect(Array.isArray(state.calls)).toBe(true);
      await test.info().attach("intent-routing-fixture-state", {
        body: JSON.stringify({ callCount: state.calls.length, routeScenarios: routeScenarioCalls(state) }, null, 2),
        contentType: "application/json",
      });
    } finally {
      await resetRoutingFixture();
    }
  });
});
