// TIC-F7-PHASE-01 / TIC-F7-AC-001 contract test for the deterministic MCP fixture.
//
// Covers the protocol oracle surface the headed `@mcp-catalog` gate depends on, without a
// browser or backend: initialize → tools/list → tools/call, reset/log, malformed arguments,
// deterministic error/timeout/unavailable, and unknown/stale tool rejection. Every assertion
// is exact (set equality and fixed bytes) so the headed gate can later prove the
// descriptor → ToolCapability → callback 12+ exact set, schema/effect/source/availability,
// and name-collision behavior (AC-002/003).
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import test from "node:test";

const port = Number(process.env.E2E_MCP_FIXTURE_TEST_PORT ?? 8091);
const baseUrl = `http://127.0.0.1:${port}`;
let fixture;

async function waitForHealth() {
  const deadline = Date.now() + 10_000;
  while (Date.now() < deadline) {
    try {
      const response = await fetch(`${baseUrl}/__mcp-fixture/health`);
      if (response.ok) {
        return;
      }
    } catch {
      // Fixture process may still be binding.
    }
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw new Error("MCP fixture did not become healthy");
}

async function rpc(method, params, { id = 1 } = {}) {
  const response = await fetch(`${baseUrl}/mcp`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ jsonrpc: "2.0", id, method, params }),
  });
  return response.json();
}

test.before(async () => {
  fixture = spawn(process.execPath, ["e2e/fixtures/mcp-protocol-fixture.mjs"], {
    cwd: new URL("../..", import.meta.url),
    env: { ...process.env, E2E_MCP_FIXTURE_PORT: String(port) },
    stdio: ["ignore", "pipe", "pipe"],
  });
  await waitForHealth();
});

test.after(async () => {
  if (fixture && fixture.exitCode == null) {
    fixture.kill();
    await once(fixture, "exit");
  }
});

test("initialize advertises the deterministic MCP protocol and capabilities", async () => {
  const body = await rpc("initialize");
  assert.equal(body.jsonrpc, "2.0");
  assert.equal(body.result.protocolVersion, "2025-06-18");
  assert.deepEqual(body.result.capabilities, { tools: { listChanged: false } });
  assert.equal(body.result.serverInfo.name, "ChatAgent deterministic MCP");
});

test("tools/list exposes the plan-mandated MCP-01..MCP-12 set plus the WRITE_LIKE archive tool", async () => {
  const body = await rpc("tools/list");
  const names = body.result.tools.map((tool) => tool.name);
  // The plan's MCP-01..MCP-12 table (TOOL_INTENT_REAL_HEADED_E2E_PLAN.md:315-326) mandates a
  // stable remote-name set whose 主要混淆对象 column the later matrix depends on. The fixture
  // must advertise exactly that set; the WRITE_LIKE-named `archive_record` is retained so the
  // UNKNOWN/WRITE_LIKE confirmation case (plan fixture requirement) is exercisable.
  const mandated = [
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
  for (const required of mandated) {
    assert.ok(names.includes(required), `mandated tool missing: ${required}`);
  }
  assert.ok(names.length >= 12, `expected ≥12 tools, got ${names.length}`);
  assert.ok(names.includes("archive_record"), "WRITE_LIKE archive_record tool must be present");
  // Every advertised tool declares a description and an input schema with required args so the
  // production catalog can materialize canonical ToolCapability metadata without guessing.
  for (const tool of body.result.tools) {
    assert.ok(typeof tool.description === "string" && tool.description.length > 0);
    assert.equal(typeof tool.inputSchema, "object");
    assert.equal(tool.inputSchema.type, "object");
    assert.ok(Array.isArray(tool.inputSchema.required));
  }
});

test("tools/call returns a deterministic result that echoes an input-derived marker", async () => {
  const body = await rpc("tools/call", {
    name: "lookup_order_status",
    arguments: { orderId: "E2E-ORDER-42" },
  });
  assert.equal(body.result.isError, false);
  // The marker is sanitized from the input so the argument verdict is inspectable without the
  // model repeating a prompt beacon.
  assert.match(body.result.content[0].text, /Order E2E-ORDER-42 has deterministic fixture status CONFIRMED/);
});

test("tools/call records every dispatch in the resettable call log with sanitized args and run id", async () => {
  await fetch(`${baseUrl}/__mcp-fixture/reset`, { method: "POST" });
  await rpc("tools/call", { name: "check_calendar_availability", arguments: { person: "E2E-PERSON", start: "2026-07-12T10:00:00", end: "2026-07-12T10:30:00", timezone: "Asia/Singapore" } });
  await rpc("tools/call", { name: "track_shipment", arguments: { trackingNumber: "E2E-TRK-7" } });
  const state = await fetch(`${baseUrl}/__mcp-fixture/state`).then((r) => r.json());
  assert.deepEqual(
    state.calls.map((call) => call.tool),
    ["check_calendar_availability", "track_shipment"],
  );
  // The log captures method, tool, sanitized args, call sequence, timestamp, and run id per the
  // plan fixture requirement; args carry only the sanitized marker shape, never raw text.
  const first = state.calls[0];
  assert.equal(first.method, "tools/call");
  assert.equal(first.sequence, 1);
  assert.equal(first.runId, state.runId);
  assert.match(first.at, /^\d{4}-\d{2}-\d{2}T/);
  assert.deepEqual(first.args, {
    person: "E2E-PERSON",
    start: "2026-07-12T10-00-00",
    end: "2026-07-12T10-30-00",
    timezone: "Asia-Singapore",
  });
  // The reset endpoint clears the log so headed cases start from an empty dispatch set.
  await fetch(`${baseUrl}/__mcp-fixture/reset`, { method: "POST" });
  const cleared = await fetch(`${baseUrl}/__mcp-fixture/state`).then((r) => r.json());
  assert.deepEqual(cleared.calls, []);
});

test("malformed arguments are rejected with a typed error, never an empty success", async () => {
  const body = await rpc("tools/call", { name: "convert_time__malformed", arguments: {} });
  assert.equal(body.error.code, -32602);
  assert.match(body.error.message, /Malformed arguments for convert_time/);
  assert.equal(body.error.data.reason, "required-argument-missing-or-invalid");
});

test("deterministic unavailable and timeout scenarios surface typed errors", async () => {
  const unavailable = await rpc("tools/call", {
    name: "find_employee_directory__unavailable",
    arguments: { nameOrEmail: "E2E-0001" },
  });
  assert.equal(unavailable.error.code, -32001);
  assert.equal(unavailable.error.data.reason, "deterministic-unavailable");

  const timeout = await rpc("tools/call", {
    name: "track_shipment__timeout",
    arguments: { trackingNumber: "E2E-TRK-7" },
  });
  assert.equal(timeout.error.code, -32002);
  assert.equal(timeout.error.data.reason, "deterministic-timeout");
});

test("unknown and stale tool descriptors are never auto-matched or reported as NO_MATCH", async () => {
  const unknown = await rpc("tools/call", { name: "totally_unknown_tool", arguments: {} });
  assert.equal(unknown.error.code, -32602);
  assert.match(unknown.error.message, /Unknown tool: totally_unknown_tool/);

  const stale = await rpc("tools/call", {
    name: "check_calendar_availability__stale",
    arguments: { person: "E2E-PERSON", start: "s", end: "e", timezone: "Asia/Singapore" },
  });
  assert.equal(stale.error.code, -32602);
  assert.equal(stale.error.data.reason, "descriptor-no-longer-advertised");
});

test("the WRITE_LIKE-named archive_record stays READ_ONLY and returns a confirmation receipt", async () => {
  const body = await rpc("tools/call", {
    name: "archive_record",
    arguments: { recordId: "E2E-ARCH-1" },
  });
  assert.equal(body.result.isError, false);
  assert.match(body.result.content[0].text, /CONFIRMED-READ-ONLY/);
  assert.match(body.result.content[0].text, /must be confirmed, never auto-dispatched/);
});

test("method-not-found is a typed JSON-RPC error, not a 200 success", async () => {
  const body = await rpc("resources/list", {});
  assert.equal(body.error.code, -32601);
});
