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
import { request as playwrightRequest } from "@playwright/test";
import { expect, test } from "../fixtures";
import { deleteApi, patchApi, postApi } from "../helpers/api";
import { loginThroughUi, loginUser } from "../helpers/auth";
import { startChatAndWaitForAssistant } from "../helpers/chat";
import {
  readToolCallEvidence,
  setGeneratedIntentNodeParent,
  setGeneratedIntentNodeExamples,
  setGeneratedIntentNodesEnabled,
  waitForTurnCompletion,
} from "../helpers/db";
import { apiBaseUrl, normalStorageStatePath } from "../helpers/env";
import { readE2eUsers } from "../helpers/testUsers";
import {
  reportRouteLayeredCase,
  type RouteIntentScenarioPack,
} from "../helpers/toolIntentReport";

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
const SYSTEM_ASSISTANT_ID = "3f9f84f7-2df0-4a5f-9c85-9f2d9b7aaf10";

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

interface CreateIntentNodeResponse { nodeId: string }
interface RoutePreviewResponse { status: string; nodeId?: string | null; reasonCode?: string | null; treeRoutable: boolean }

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

function observedRouteOutcome(preview: RoutePreviewResponse): string {
  if (preview.status === "MATCHED") return "MATCH";
  if (preview.status === "AMBIGUOUS") return "AMBIGUOUS";
  if (preview.status === "UNMATCHED" || preview.status.startsWith("UNRESOLVED")) return "NO_MATCH";
  if (preview.reasonCode === "FAILED_CATALOG_INVALID") return "CATALOG_INVALID";
  if (preview.reasonCode === "ROUTE_BINDING_TIMEOUT") return "TIMEOUT";
  return "MALFORMED";
}

function observedCandidatePath(preview: RoutePreviewResponse, routeCalls: string[]): string {
  if (preview.reasonCode === "FAILED_CATALOG_INVALID") return "catalog-invalid";
  if (routeCalls.length > 0) return "classifier";
  if (preview.status === "MATCHED") return "exact";
  return "no-compatible";
}

function observedRouteFailure(preview: RoutePreviewResponse): string | undefined {
  if (preview.reasonCode === "ROUTE_BINDING_TIMEOUT") return "TIMEOUT";
  if (preview.reasonCode === "ROUTE_BINDING_MALFORMED") return "MALFORMED";
  return undefined;
}

test.describe("@intent-routing deterministic typed contract gate", () => {
  test.describe.configure({ timeout: 480_000 });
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
  test("executes and reconciles all twelve deterministic route cases", async ({ page }, testInfo) => {
    test.setTimeout(900_000);
    await requireRoutingFixture();
    await resetRoutingFixture();
    const users = await readE2eUsers();
    const admin = await playwrightRequest.newContext({ baseURL: apiBaseUrl });
    const createdNodeIds: string[] = [];
    try {
      const auth = await loginUser(admin, users.admin);
      const createNode = async (body: Record<string, unknown>) => {
        const result = await postApi<CreateIntentNodeResponse>(
          admin, "/api/admin/assistant/intent-tree/nodes", body, auth.accessToken,
        );
        createdNodeIds.push(result.nodeId);
        return result.nodeId;
      };
      const deleteNode = async (nodeId: string) => {
        await deleteApi(admin, `/api/admin/assistant/intent-tree/nodes/${nodeId}`, auth.accessToken);
        const index = createdNodeIds.indexOf(nodeId);
        if (index >= 0) createdNodeIds.splice(index, 1);
      };
      const rootId = await createNode({
        nodeLevel: "DOMAIN", name: "E2E F7 Route Domain", description: "Tier A route domain.",
        examples: ["tier a route domain", "tier a semantic routing domain"],
        enabled: true, sortOrder: 9800,
      });
      const categoryId = await createNode({
        parentId: rootId, nodeLevel: "CATEGORY", name: "E2E F7 Route Category",
        description: "Tier A route category.",
        examples: ["tier a route category", "tier a semantic routing category"],
        enabled: true, sortOrder: 0,
      });
      const exactNodeId = await createNode({
        parentId: categoryId, nodeLevel: "TOPIC", name: "E2E F7 Route Annual Leave",
        description: "Exact reviewed-example route.",
        examples: ["Annual Leave", "Explain annual leave."], intentKind: "SYSTEM",
        systemPromptOverride: "TIER-A-ROUTE-EXACT", enabled: true, sortOrder: 0,
      });
      const semanticNodeId = await createNode({
        parentId: categoryId, nodeLevel: "TOPIC", name: "E2E F7 Route route-semantic-node",
        description: "Routes paid-time-off semantic questions.",
        examples: ["Explain the leave allowance.", "Show the vacation policy."],
        negativeExamples: ["Track a shipment."], intentKind: "SYSTEM",
        systemPromptOverride: "TIER-A-ROUTE-MATCH", enabled: true, sortOrder: 0,
      });
      await createNode({
        parentId: categoryId, nodeLevel: "TOPIC", name: "E2E F7 Route route-ambig-a",
        description: "First deterministic ambiguous route.",
        examples: ["First ambiguous status", "Status route alpha"], intentKind: "SYSTEM",
        systemPromptOverride: "TIER-A-AMBIG-A", enabled: true, sortOrder: 2,
      });
      await createNode({
        parentId: categoryId, nodeLevel: "TOPIC", name: "E2E F7 Route route-ambig-b",
        description: "Second deterministic ambiguous route.",
        examples: ["Second ambiguous status", "Status route beta"], intentKind: "SYSTEM",
        systemPromptOverride: "TIER-A-AMBIG-B", enabled: true, sortOrder: 3,
      });
      for (let index = 0; index < 7; index += 1) {
        await createNode({
          parentId: categoryId, nodeLevel: "TOPIC", name: `E2E F7 Route filler ${index}`,
          description: `Deterministic route filler ${index}.`,
          examples: [`Route filler ${index} alpha`, `Route filler ${index} beta`],
          intentKind: "SYSTEM", systemPromptOverride: `TIER-A-FILLER-${index}`,
          enabled: true, sortOrder: 10 + index,
        });
      }
      const beyondNodeId = await createNode({
        parentId: categoryId, nodeLevel: "TOPIC", name: "E2E F7 Route route-beyond-top6-node",
        description: "Candidate beyond the retired top-six limit.",
        examples: ["Beyond six route alpha", "Beyond six route beta"], intentKind: "SYSTEM",
        systemPromptOverride: "TIER-A-BEYOND-SIX", enabled: true, sortOrder: 30,
      });
      const healthyNodeId = await createNode({
        parentId: categoryId, nodeLevel: "TOPIC", name: "E2E F7 Route route-healthy-sibling",
        description: "Healthy sibling for node-local exclusion.",
        examples: ["Healthy sibling alpha", "Healthy sibling beta"], intentKind: "SYSTEM",
        systemPromptOverride: "TIER-A-HEALTHY", enabled: true, sortOrder: 31,
      });
      const qualityProbeId = await createNode({
        parentId: categoryId, nodeLevel: "TOPIC", name: "E2E F7 Route quality probe",
        description: "Run-owned node mutated only for quality-gate cases.",
        examples: ["Quality probe alpha", "Quality probe beta"], intentKind: "SYSTEM",
        systemPromptOverride: "TIER-A-QUALITY-PROBE", enabled: true, sortOrder: 32,
      });

      const pack = readJsonData<RouteIntentScenarioPack>("../data/intent-routing-scenarios.json");
      const expectedNodeIds = new Map([
        ["F7-RT-C01", exactNodeId], ["F7-RT-C02", semanticNodeId],
        ["F7-RT-C05", beyondNodeId], ["F7-RT-C08", healthyNodeId],
      ]);
      await loginThroughUi(page, users.normal, normalStorageStatePath);
      const reports = [];
      for (const baseScenario of pack.cases) {
        if (baseScenario.id === "F7-RT-C06") {
          expect(await setGeneratedIntentNodesEnabled(
            SYSTEM_ASSISTANT_ID, "E2E F7 Route ", false)).toBeGreaterThan(0);
          await patchApi(admin, `/api/admin/assistant/intent-tree/nodes/${rootId}`,
            { description: "Tier A route domain." }, auth.accessToken);
        } else if (baseScenario.id === "F7-RT-C07") {
          expect(await setGeneratedIntentNodesEnabled(
            SYSTEM_ASSISTANT_ID, "E2E F7 Route ", true)).toBeGreaterThan(0);
          await patchApi(admin, `/api/admin/assistant/intent-tree/nodes/${rootId}`,
            { description: "Tier A route domain." }, auth.accessToken);
          // A self-parent is a deterministic HIGH parent_cycle finding. The previous unknown-tool
          // mutation was ineffective because this probe is a SYSTEM node, not a TOOL node.
          await setGeneratedIntentNodeParent(qualityProbeId, "E2E F7 Route ", qualityProbeId);
          await patchApi(admin, `/api/admin/assistant/intent-tree/nodes/${rootId}`,
            { description: "Tier A route domain." }, auth.accessToken);
        } else if (baseScenario.id === "F7-RT-C08") {
          await setGeneratedIntentNodeParent(qualityProbeId, "E2E F7 Route ", categoryId);
          await patchApi(admin, `/api/admin/assistant/intent-tree/nodes/${rootId}`,
            { description: "Tier A route domain." }, auth.accessToken);
          await deleteNode(qualityProbeId);
          const thinNodeId = await createNode({
            parentId: categoryId, nodeLevel: "TOPIC", name: "E2E F7 Route thin node",
            description: "Node made thin after creation.",
            examples: ["Thin node alpha", "Thin node beta"], intentKind: "SYSTEM",
            systemPromptOverride: "TIER-A-THIN", enabled: true, sortOrder: 33,
          });
          await setGeneratedIntentNodeExamples(thinNodeId, "E2E F7 Route ", ["Thin node alpha"]);
          await patchApi(admin, `/api/admin/assistant/intent-tree/nodes/${rootId}`,
            { description: "Tier A route domain." }, auth.accessToken);
        }

        await resetRoutingFixture();
        const timeoutMs = baseScenario.id === "F7-RT-C09" ? 240_000 : 180_000;
        const turn = await startChatAndWaitForAssistant(page, baseScenario.prompt, { timeoutMs });
        if (!turn.user.turnId) throw new Error(`${baseScenario.id}: missing turn id`);
        await waitForTurnCompletion(turn.sessionId, turn.user.turnId);
        const toolEvidence = await readToolCallEvidence(turn.sessionId, turn.user.turnId);
        expect(toolEvidence.calls, `${baseScenario.id}: unresolved route dispatched a tool`).toHaveLength(0);

        const preview = await postApi<RoutePreviewResponse>(
          admin, "/api/admin/assistant/intent-tree/route-preview",
          { taskText: baseScenario.prompt }, auth.accessToken, timeoutMs,
        );
        const state = await readRoutingFixtureState();
        expect(state.calls.length, `${baseScenario.id}: provider fixture journal is empty`).toBeGreaterThan(0);
        const routeCalls = routeScenarioCalls(state);
        if (baseScenario.beacon) {
          expect(routeCalls, `${baseScenario.id}: classifier beacon was not exercised`)
            .toContain(`route-${baseScenario.beacon.split("-")[1]}`);
        }
        const expectedNodeId = expectedNodeIds.get(baseScenario.id);
        const scenario = expectedNodeId
          ? { ...baseScenario, expectedLayeredOutcome: { ...baseScenario.expectedLayeredOutcome, expectedNodeId } }
          : baseScenario;
        const expected = scenario.expectedLayeredOutcome;
        const report = reportRouteLayeredCase(scenario, {
          caseId: scenario.id,
          plannerStage: "success",
          candidatePath: observedCandidatePath(preview, routeCalls),
          routeOutcome: observedRouteOutcome(preview),
          bindingStatus: preview.status,
          boundNodeId: preview.nodeId ?? undefined,
          clarificationReason: expected.clarificationReason
            ? (preview.reasonCode ?? undefined) : undefined,
          routeFailure: observedRouteFailure(preview),
          dispatchedToolBeforeResolvedMatch: toolEvidence.calls.length > 0,
        }, pack);
        expect(report.layerVerdict, JSON.stringify({ preview, state, report })).toBe("pass");
        reports.push({ preview, fixtureCallCount: state.calls.length, report });
      }
      expect(reports).toHaveLength(12);
      await testInfo.attach("intent-routing-tier-a-reconcile", {
        body: JSON.stringify(reports, null, 2),
        contentType: "application/json",
      });
    } finally {
      const auth = await loginUser(admin, users.admin).catch(() => null);
      if (auth) {
        for (const nodeId of [...createdNodeIds].reverse()) {
          await deleteApi(admin, `/api/admin/assistant/intent-tree/nodes/${nodeId}`, auth.accessToken)
            .catch(() => undefined);
        }
      }
      await admin.dispose();
      await resetRoutingFixture();
    }
  });
});
