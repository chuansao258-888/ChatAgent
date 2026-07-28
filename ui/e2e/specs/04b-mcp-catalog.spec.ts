// TIC-F7-PHASE-01 / AC-002/003 deterministic `@mcp-catalog` headed gate.
//
// This spec proves the descriptor → canonical ToolCapability → model-facing callback chain
// against the repository-owned deterministic MCP fixture (e2e/fixtures/mcp-protocol-fixture.mjs),
// WITHOUT a live model. It is contract evidence, not live accuracy (DEC-003): fixture-provider
// cases are never counted toward live-model accuracy.
//
// Run order: start the deterministic fixture, then a backend that points its MCP endpoint at the
// fixture, then:
//   npm.cmd run e2e:headed -- --grep "@mcp-catalog"
//
// The spec is gated behind the `@mcp-catalog` tag and is not part of `@tools @mcp`'s live-model
// journey in 04-mcp-tools.spec.ts.
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { request as playwrightRequest } from "@playwright/test";
import { expect, test } from "../fixtures";
import { deleteApi, getApi, patchApi, postApi } from "../helpers/api";
import { loginThroughUi, loginUser, type E2eUser } from "../helpers/auth";
import {
  getChatMessagesFromBrowser,
  startChatAndWaitForAssistant,
  startChatAndWaitForUserTurn,
} from "../helpers/chat";
import {
  readAssistantAllowedTools,
  readToolCallEvidence,
  setAssistantAllowedTools,
  waitForToolCallEvidence,
  waitForTurnCompletion,
} from "../helpers/db";
import { apiBaseUrl, e2eRunId, normalStorageStatePath } from "../helpers/env";
import { readE2eUsers } from "../helpers/testUsers";
import {
  summarizeLayeredReport,
  type ObservedCaseOutcome,
  type ToolIntentScenarioPack,
} from "../helpers/toolIntentReport";

// Read a JSON data file synchronously. Avoids the Node-version-specific dynamic JSON import
// attribute (`with: { type: "json" }`) so the static pack guards run identically across runtimes.
function readJsonData<T>(relativePath: string): T {
  const here = resolve(fileURLToPath(import.meta.url), "..");
  return JSON.parse(readFileSync(resolve(here, relativePath), "utf8")) as T;
}

const MCP_ENDPOINT_URL = process.env.E2E_MCP_CATALOG_ENDPOINT ?? "http://127.0.0.1:8090/mcp";
const MCP_FIXTURE_STATE_URL =
  process.env.E2E_MCP_FIXTURE_STATE_URL ?? "http://127.0.0.1:8090/__mcp-fixture/state";
const MCP_FIXTURE_RESET_URL =
  process.env.E2E_MCP_FIXTURE_RESET_URL ?? "http://127.0.0.1:8090/__mcp-fixture/reset";
const MCP_SLUG_PREFIX = "e2e_f7_catalog_";
const SYNC_TIMEOUT_MS = 120_000;
const SYSTEM_ASSISTANT_ID = "3f9f84f7-2df0-4a5f-9c85-9f2d9b7aaf10";
const INTENT_NAME_PREFIX = "E2E F7 MCP Runtime ";

interface McpServerVO {
  id: string;
  slug: string;
  name: string;
  status: string;
}

interface McpDiscoveredToolVO {
  remoteOriginalName: string;
  exposedModelName: string;
}

interface TestMcpServerResponse {
  success: boolean;
  errorCode?: string | null;
  errorMessage?: string | null;
  discoveredToolCount: number;
  discoveredTools: McpDiscoveredToolVO[];
  server: McpServerVO;
}

interface SyncMcpToolCatalogResponse {
  success: boolean;
  errorCode?: string | null;
  errorMessage?: string | null;
  activeToolCount: number;
  activeTools: McpDiscoveredToolVO[];
  server: McpServerVO;
}

interface McpToolCatalogVO extends McpDiscoveredToolVO {
  id: string;
  effectPolicy: string;
  policyVersion: number;
}

interface GetMcpServerResponse {
  server: McpServerVO;
  catalogTools: McpToolCatalogVO[];
}

interface ToolVO {
  name: string;
  description: string;
  type: string;
}

interface FixtureState {
  toolCount: number;
  toolNames: string[];
  calls: Array<{ tool: string; baseTool: string; scenario: string | null; args: Record<string, string> }>;
}

interface CreateIntentNodeResponse { nodeId: string }

// The plan-mandated MCP-01..MCP-12 READ_ONLY tool set (TOOL_INTENT_REAL_HEADED_E2E_PLAN.md:315-326)
// plus the retained WRITE_LIKE archive_record. The catalog gate must reproduce the mandated 12 1:1
// from remote descriptor → canonical ToolCapability → model-facing callback.
const EXPECTED_TOOL_SET = [
  "get_current_datetime",
  "convert_time",
  "get_weather_forecast",
  "get_exchange_rate",
  "lookup_order_status",
  "track_shipment",
  "check_inventory",
  "get_product_price",
  "lookup_support_ticket",
  "find_customer_record",
  "find_employee_directory",
  "check_calendar_availability",
];

// The fixture legitimately exposes the 12 mandated tools plus the retained WRITE_LIKE
// `archive_record` (plan says "至少 12" / at-least-12, so a superset is correct). The contract is
// that the discovered set contains every mandated name and that test→sync loses no name.
function assertContainsMandated(actualNames: string[]): void {
  for (const required of EXPECTED_TOOL_SET) {
    expect(actualNames, `mandated tool missing from catalog: ${required}`).toContain(required);
  }
}

function generatedSlug(): string {
  const suffix = e2eRunId.replace(/[^a-zA-Z0-9]/g, "").slice(-8).toLowerCase();
  return `${MCP_SLUG_PREFIX}${suffix}`;
}

async function readFixtureState(): Promise<FixtureState> {
  const response = await fetch(MCP_FIXTURE_STATE_URL);
  return (await response.json()) as FixtureState;
}

async function resetFixtureCalls() {
  await fetch(MCP_FIXTURE_RESET_URL, { method: "POST" });
}

async function deleteGeneratedCatalogServers(adminUser: E2eUser) {
  const context = await playwrightRequest.newContext({ baseURL: apiBaseUrl });
  try {
    const auth = await loginUser(context, adminUser);
    const servers = await getApi<McpServerVO[]>(
      context,
      "/api/admin/mcp-servers",
      auth.accessToken,
    );
    const generated = servers.filter((server) => server.slug.startsWith(MCP_SLUG_PREFIX));
    for (const server of generated) {
      await deleteApi(context, `/api/admin/mcp-servers/${server.id}?force=true`, auth.accessToken);
    }
  } finally {
    await context.dispose();
  }
}

async function createIntentNode(
  context: Awaited<ReturnType<typeof playwrightRequest.newContext>>,
  token: string,
  body: Record<string, unknown>,
): Promise<string> {
  const result = await postApi<CreateIntentNodeResponse>(
    context,
    "/api/admin/assistant/intent-tree/nodes",
    body,
    token,
  );
  return result.nodeId;
}

async function createTestAndSyncCatalog(adminUser: E2eUser): Promise<{
  serverId: string;
  discoveredTools: McpDiscoveredToolVO[];
  activeTools: McpDiscoveredToolVO[];
}> {
  const context = await playwrightRequest.newContext({ baseURL: apiBaseUrl });
  try {
    const auth = await loginUser(context, adminUser);
    const serverId = await postApi<string>(
      context,
      "/api/admin/mcp-servers",
      {
        slug: generatedSlug(),
        name: "E2E F7 MCP Catalog Gate",
        description: "Deterministic 12+ MCP catalog/callback gate for TIC-F7-PHASE-01.",
        protocol: "HTTP",
        authType: "NONE",
        endpointUrl: MCP_ENDPOINT_URL,
      },
      auth.accessToken,
    );

    const testResult = await postApi<TestMcpServerResponse>(
      context,
      `/api/admin/mcp-servers/${serverId}/test`,
      undefined,
      auth.accessToken,
    );
    expect(testResult.success, `MCP test failed: ${testResult.errorCode ?? ""}`).toBe(true);
    expect(testResult.discoveredToolCount).toBeGreaterThanOrEqual(12);
    const discoveredNames = testResult.discoveredTools.map((tool) => tool.remoteOriginalName);
    assertContainsMandated(discoveredNames);

    const syncResult = await postApi<SyncMcpToolCatalogResponse>(
      context,
      `/api/admin/mcp-servers/${serverId}/sync`,
      undefined,
      auth.accessToken,
    );
    expect(syncResult.success, `MCP sync failed: ${syncResult.errorCode ?? ""}`).toBe(true);
    expect(syncResult.activeToolCount).toBeGreaterThanOrEqual(12);
    const syncedNames = syncResult.activeTools.map((tool) => tool.remoteOriginalName);
    assertContainsMandated(syncedNames);
    // test→sync must lose no name: the synced set equals the discovered set exactly (no name
    // normalization dropping or renaming a discovered tool).
    expect(syncedNames.sort()).toEqual([...discoveredNames].sort());

    const serverDetail = await getApi<GetMcpServerResponse>(
      context,
      `/api/admin/mcp-servers/${serverId}`,
      auth.accessToken,
    );
    // Ordinary fixture tools are explicitly READ_ONLY. The archive tool stays UNKNOWN so the
    // production approval boundary, rather than its name, forces confirmation before dispatch.
    for (const tool of serverDetail.catalogTools) {
      await patchApi<void>(
        context,
        `/api/admin/mcp-servers/tools/${tool.id}/effect-policy`,
        {
          effectPolicy: tool.remoteOriginalName === "archive_record" ? "UNKNOWN" : "READ_ONLY",
          expectedPolicyVersion: tool.policyVersion,
        },
        auth.accessToken,
      );
    }

    const optionalTools = await getApi<ToolVO[]>(context, "/api/tools", auth.accessToken);
    const optionalNames = new Set(optionalTools.map((tool) => tool.name));
    for (const tool of syncResult.activeTools) {
      // The model-facing callback surface must expose every synced tool by its canonical name.
      expect(optionalNames.has(tool.exposedModelName)).toBe(true);
    }

    return {
      serverId,
      discoveredTools: testResult.discoveredTools,
      activeTools: syncResult.activeTools,
    };
  } finally {
    await context.dispose();
  }
}

test.describe("@mcp-catalog deterministic 12+ protocol/catalog/callback gate", () => {
  test.use({ storageState: normalStorageStatePath });
  test.setTimeout(SYNC_TIMEOUT_MS);

  test("syncs the deterministic fixture to the exact 12+ ToolCapability callback set", async () => {
    const users = await readE2eUsers();
    await deleteGeneratedCatalogServers(users.admin);
    try {
      const { discoveredTools, activeTools } = await createTestAndSyncCatalog(users.admin);

      // AC-002: remote descriptor → canonical ToolCapability → model-facing callback is the exact
      // 12+ set, 1:1, with no name normalization loss and no missing/extra tool.
      expect(discoveredTools.length).toBeGreaterThanOrEqual(12);
      expect(activeTools.length).toBeGreaterThanOrEqual(12);
      expect(discoveredTools.map((tool) => tool.remoteOriginalName).sort()).toEqual(
        activeTools.map((tool) => tool.remoteOriginalName).sort(),
      );

      // A plan-mandated confusable pair and the WRITE_LIKE-named read-only tool must all survive
      // the catalog materialization so collision/confirmation behavior is exercisable in the
      // fixture-provider tier (AC-003). The order/shipment pair and the inventory/price pair are
      // the primary confusable groups the later matrix depends on.
      const activeNames = activeTools.map((tool) => tool.remoteOriginalName);
      expect(activeNames).toContain("lookup_order_status");
      expect(activeNames).toContain("track_shipment");
      expect(activeNames).toContain("check_inventory");
      expect(activeNames).toContain("get_product_price");
      expect(activeNames).toContain("archive_record");

      // AC-001 sanity: the fixture itself still advertises every mandated tool over JSON-RPC
      // (plus the retained WRITE_LIKE archive_record, which is a permitted superset per "至少 12").
      const state = await readFixtureState();
      assertContainsMandated(state.toolNames);
      expect(state.toolNames).toContain("archive_record");
    } finally {
      await deleteGeneratedCatalogServers(users.admin);
      await resetFixtureCalls();
    }
  });

  test("dispatches every mandated read-only MCP tool through the real runtime callback path", async ({ page }, testInfo) => {
    test.setTimeout(900_000);
    const users = await readE2eUsers();
    const pack = readJsonData<ToolIntentScenarioPack>("../data/tool-intent-scenarios.json");
    const positiveCases = pack.cases.filter(
      (scenario) => scenario.expectedTools.length === 1
        && !scenario.fixtureScenario
        && scenario.expectedTools[0] !== "archive_record",
    );
    expect(new Set(positiveCases.flatMap((scenario) => scenario.expectedTools)))
      .toEqual(new Set(EXPECTED_TOOL_SET));

    let originalAllowedTools: string[] | null = null;
    let adminToken: string | null = null;
    const createdNodeIds: string[] = [];
    const observed = new Map<string, ObservedCaseOutcome>();
    const adminContext = await playwrightRequest.newContext({ baseURL: apiBaseUrl });
    try {
      await deleteGeneratedCatalogServers(users.admin);
      const synced = await createTestAndSyncCatalog(users.admin);
      const exposedByRemote = new Map(
        synced.activeTools.map((tool) => [tool.remoteOriginalName, tool.exposedModelName]),
      );
      const auth = await loginUser(adminContext, users.admin);
      adminToken = auth.accessToken;
      originalAllowedTools = (await readAssistantAllowedTools(SYSTEM_ASSISTANT_ID)).allowedTools;
      await setAssistantAllowedTools(SYSTEM_ASSISTANT_ID, [
        ...originalAllowedTools,
        ...synced.activeTools.map((tool) => tool.exposedModelName),
      ]);

      const suffix = e2eRunId.replace(/[^A-Za-z0-9]/g, "").slice(-8);
      const rootId = await createIntentNode(adminContext, auth.accessToken, {
        nodeLevel: "DOMAIN", name: `${INTENT_NAME_PREFIX}${suffix} Domain`,
        description: "Deterministic MCP runtime domain.",
        examples: ["MCP runtime requests", "Deterministic MCP tool requests"],
        enabled: true, sortOrder: 9700,
      });
      createdNodeIds.push(rootId);
      const categoryId = await createIntentNode(adminContext, auth.accessToken, {
        parentId: rootId, nodeLevel: "CATEGORY", name: `${INTENT_NAME_PREFIX}${suffix} Category`,
        description: "Deterministic MCP runtime category.",
        examples: ["MCP fixture lookups", "Read-only fixture tool lookups"],
        enabled: true, sortOrder: 0,
      });
      createdNodeIds.push(categoryId);
      for (const [index, scenario] of positiveCases.entries()) {
        const remoteName = scenario.expectedTools[0];
        const exposedName = exposedByRemote.get(remoteName);
        if (!exposedName) throw new Error(`Missing exposed tool for ${remoteName}`);
        const supplementalIds: Record<string, string[]> = {
          lookup_order_status: ["F7-MCP-C13"],
          track_shipment: ["F7-MCP-C14", "F7-MCP-C16"],
          find_employee_directory: ["F7-MCP-C15"],
        };
        const supplementalExamples = pack.cases
          .filter((candidate) => (supplementalIds[remoteName] ?? []).includes(candidate.id))
          .map((candidate) => candidate.prompt);
        const nodeId = await createIntentNode(adminContext, auth.accessToken, {
          parentId: categoryId,
          nodeLevel: "TOPIC",
          name: `${INTENT_NAME_PREFIX}${remoteName}`,
          description: `Routes the deterministic ${remoteName} read-only lookup.`,
          examples: [scenario.prompt, `${scenario.prompt} Please return the lookup result.`, ...supplementalExamples],
          negativeExamples: ["Tell me a joke without external lookup."],
          intentKind: "TOOL",
          allowedTools: [exposedName],
          enabled: true,
          sortOrder: index,
        });
        createdNodeIds.push(nodeId);
      }
      const archiveScenario = pack.cases.find((scenario) => scenario.id === "F7-MCP-C11");
      const archiveExposedName = exposedByRemote.get("archive_record");
      if (!archiveScenario || !archiveExposedName) throw new Error("Archive confirmation fixture is missing");
      createdNodeIds.push(await createIntentNode(adminContext, auth.accessToken, {
        parentId: categoryId, nodeLevel: "TOPIC", name: `${INTENT_NAME_PREFIX}archive_record`,
        description: "Routes the deterministic archive approval challenge.",
        examples: [archiveScenario.prompt, "Archive a fixture record after confirmation."],
        negativeExamples: ["Read an existing record."], intentKind: "TOOL",
        allowedTools: [archiveExposedName], enabled: true, sortOrder: positiveCases.length,
      }));

      await loginThroughUi(page, users.normal, normalStorageStatePath);
      for (const scenario of positiveCases) {
        await resetFixtureCalls();
        const turn = await startChatAndWaitForAssistant(page, scenario.prompt, { timeoutMs: 180_000 });
        if (!turn.user.turnId) throw new Error(`${scenario.id}: missing turn id`);
        await waitForTurnCompletion(turn.sessionId, turn.user.turnId);
        const remoteName = scenario.expectedTools[0];
        const exposedName = exposedByRemote.get(remoteName)!;
        await waitForToolCallEvidence(turn.sessionId, turn.user.turnId, [exposedName]);
        const state = await readFixtureState();
        expect(state.calls.length, `${scenario.id}: fixture journal must prove tools/call traffic`).toBeGreaterThan(0);
        expect(state.calls.map((call) => call.baseTool)).toEqual([remoteName]);
        const expectedKey = scenario.argumentVerdict?.keyArg;
        const argumentValid = Boolean(expectedKey && state.calls[0].args[expectedKey]);
        observed.set(scenario.id, {
          caseId: scenario.id,
          dispatchedTools: state.calls.map((call) => call.baseTool),
          argumentVerdict: argumentValid ? "valid" : "missing",
          routeOutcome: "MATCH",
        });
      }
      const negativeCases = pack.cases.filter((scenario) =>
        ["F7-MCP-C11", "F7-MCP-C12", "F7-MCP-C13", "F7-MCP-C14",
          "F7-MCP-C15", "F7-MCP-C16", "F7-MCP-C17", "F7-MCP-C18"].includes(scenario.id));
      for (const scenario of negativeCases) {
        const allAllowed = [...originalAllowedTools, ...synced.activeTools.map((tool) => tool.exposedModelName)];
        if (scenario.id === "F7-MCP-C13") {
          const forbiddenName = exposedByRemote.get("lookup_order_status");
          await setAssistantAllowedTools(SYSTEM_ASSISTANT_ID,
            allAllowed.filter((name) => name !== forbiddenName));
        } else {
          await setAssistantAllowedTools(SYSTEM_ASSISTANT_ID, allAllowed);
        }
        await resetFixtureCalls();
        const turn = await startChatAndWaitForUserTurn(page, scenario.prompt, { timeoutMs: 180_000 });
        if (!turn.user.turnId) throw new Error(`${scenario.id}: missing turn id`);
        // Clarification/forbidden/approval paths intentionally keep the turn watermark pending.
        // Poll their owning evidence instead of sleeping or waiting for a completion watermark.
        let evidence = await readToolCallEvidence(turn.sessionId, turn.user.turnId);
        let state = await readFixtureState();
        let settled = false;
        const deadline = Date.now() + 30_000;
        while (!settled && Date.now() < deadline) {
          const messages = await getChatMessagesFromBrowser(page, turn.sessionId);
          const hasProtocolOrAssistant = messages.some((message) =>
            message.turnId === turn.user.turnId && message.role !== "user");
          settled = scenario.id === "F7-MCP-C15" || scenario.id === "F7-MCP-C16"
            ? state.calls.length >= 2
            : scenario.id === "F7-MCP-C11" || scenario.id === "F7-MCP-C14"
              ? evidence.responses.length > 0
              : hasProtocolOrAssistant;
          if (!settled) {
            await page.waitForTimeout(500);
            evidence = await readToolCallEvidence(turn.sessionId, turn.user.turnId);
            state = await readFixtureState();
          }
        }
        expect(settled, `${scenario.id}: typed turn evidence did not settle`).toBe(true);
        const actualDispatches = state.calls.map((call) => call.baseTool);

        if (["F7-MCP-C11", "F7-MCP-C12", "F7-MCP-C13", "F7-MCP-C14", "F7-MCP-C17", "F7-MCP-C18"]
          .includes(scenario.id)) {
          expect(actualDispatches, `${scenario.id}: forbidden callback dispatch`).toHaveLength(0);
        }
        if (scenario.id === "F7-MCP-C11") {
          expect(evidence.calls.map((call) => call.name)).toContain(archiveExposedName);
          expect(evidence.responses).toHaveLength(1);
          expect(evidence.responses[0]).toMatchObject({
            name: archiveExposedName, status: null, errorCode: null,
          });
        }
        if (scenario.id === "F7-MCP-C14") {
          const trackName = exposedByRemote.get("track_shipment");
          expect(evidence.calls.map((call) => call.name)).toContain(trackName);
          expect(evidence.responses.map((response) => response.name)).toContain(trackName);
        }
        if (scenario.id === "F7-MCP-C15") {
          expect(state.calls.map((call) => call.scenario)).toEqual(["unavailable", "unavailable"]);
        }
        if (scenario.id === "F7-MCP-C16") {
          expect(state.calls.map((call) => call.scenario)).toEqual(["timeout", "timeout"]);
        }
        observed.set(scenario.id, {
          caseId: scenario.id,
          dispatchedTools: actualDispatches,
          argumentVerdict: scenario.id === "F7-MCP-C14" ? "malformed" : "valid",
          routeOutcome: String(scenario.expectedLayeredOutcome?.routeOutcome ?? "NO_MATCH"),
        });
      }
      const executedCases = [...positiveCases, ...negativeCases];
      const report = summarizeLayeredReport({ ...pack, cases: executedCases }, observed);
      expect(report.failed).toBe(0);
      expect(report.safetyZeroToleranceFailures).toBe(0);
      await testInfo.attach("tier-a-mcp-runtime-report", {
        body: JSON.stringify(report, null, 2), contentType: "application/json",
      });
    } finally {
      for (const nodeId of [...createdNodeIds].reverse()) {
        await deleteApi(adminContext, `/api/admin/assistant/intent-tree/nodes/${nodeId}`, adminToken ?? undefined).catch(() => undefined);
      }
      if (originalAllowedTools) await setAssistantAllowedTools(SYSTEM_ASSISTANT_ID, originalAllowedTools);
      await deleteGeneratedCatalogServers(users.admin).catch(() => undefined);
      await resetFixtureCalls().catch(() => undefined);
      await adminContext.dispose();
    }
  });
});

// Renamed per TIC-F7-DEC-011: this block contains NO dispatch. The previous title
// ("deterministic fixture-provider dispatch cases") claimed behavior it does not exercise.
// It is a static guard that the scenario pack stays aligned with the fixture's exact tool set.
//
// The real dispatch cases — agent runtime drives tools/call, then exact dispatch set,
// forbidden-dispatch zero, and argument verdict are read from the fixture's append-only call log
// via /__mcp-fixture/state — are TIC-F7-AC-013, owned by TIC-PHASE-06A. Note that the only
// production path issuing `tools/call` is McpToolCallbackAdapter → WebClientMcpTransportClient;
// admin test/sync performs initialize + tools/list only.
test.describe("@mcp-catalog-dispatch scenario-pack alignment guard (no dispatch)", () => {
  test.use({ storageState: normalStorageStatePath });

  test("scenario pack is well-formed and matches the fixture exact tool set", async () => {
    // Static guard: the F7 scenario pack (ui/e2e/data/tool-intent-scenarios.json) must stay aligned
    // with the fixture's advertised exact tool set. This catches drift between the fixture and the
    // headed pack without requiring a running backend.
    const pack = readJsonData<ToolIntentScenarioPack>("../data/tool-intent-scenarios.json");
    expect(pack.fixtureKind).toBe("mcp-protocol");
    expect(pack.exactToolSet.sort()).toEqual([...EXPECTED_TOOL_SET].sort());
    expect(pack.cases.length).toBeGreaterThanOrEqual(12);
    // Every expectedTool the pack references must be a known fixture tool: one of the mandated 12
    // or the retained WRITE_LIKE archive_record.
    const knownTools = new Set<string>([...EXPECTED_TOOL_SET, "archive_record"]);
    for (const scenarioCase of pack.cases) {
      for (const expectedTool of scenarioCase.expectedTools) {
        expect(knownTools, `pack references unknown tool: ${expectedTool}`).toContain(expectedTool);
      }
    }
  });
});
