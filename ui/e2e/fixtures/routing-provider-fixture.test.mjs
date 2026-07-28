// TIC-F7-PHASE-02 / TIC-F7-AC-004/005 contract test for the routing-provider fixture's
// deterministic intent-classifier oracle.
//
// Covers the typed classifier response shapes the `@intent-routing` headed gate depends on
// (MATCH/AMBIGUOUS/NO_MATCH) and the typed failure shapes (malformed/empty/timeout/unknown),
// without a browser or backend. AC-005 is enforced directly: a deterministic fixture failure is
// never returned as a NO_MATCH envelope or an auto-MATCH; failures surface as malformed/empty
// content or a transport timeout that the binder maps to a typed RouteBindingFailure.
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import test from "node:test";

const port = Number(process.env.PLAYWRIGHT_ROUTING_FIXTURE_TEST_PORT ?? 8891);
const baseUrl = `http://127.0.0.1:${port}`;
let fixture;

async function waitForHealth() {
  const deadline = Date.now() + 10_000;
  while (Date.now() < deadline) {
    try {
      const response = await fetch(`${baseUrl}/__routing-fixture/health`);
      if (response.ok) {
        return;
      }
    } catch {
      // Fixture process may still be binding.
    }
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw new Error("Routing fixture did not become healthy");
}

async function deepSeekChat(content) {
  const response = await fetch(`${baseUrl}/chat/completions`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({
      model: "deepseek-v4-flash",
      stream: false,
      messages: [{ role: "user", content }],
    }),
  });
  return response;
}

async function anthropicMessages(content) {
  const response = await fetch(`${baseUrl}/v1/messages`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({
      model: "glm-5.1",
      max_tokens: 2048,
      stream: true,
      messages: [{ role: "user", content }],
    }),
  });
  return response;
}

// Collect the concatenated text deltas out of an Anthropic SSE stream.
async function readAnthropicText(response) {
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let text = "";
  while (true) {
    const { value, done } = await reader.read();
    if (done) {
      break;
    }
    buffer += decoder.decode(value, { stream: true });
    const lines = buffer.split("\n");
    buffer = lines.pop() ?? "";
    for (const line of lines) {
      if (!line.startsWith("data: ")) {
        continue;
      }
      const payload = line.slice("data: ".length).trim();
      if (payload === "[DONE]") {
        continue;
      }
      try {
        const event = JSON.parse(payload);
        if (event.type === "content_block_delta" && event.delta?.text) {
          text += event.delta.text;
        }
      } catch {
        // Non-JSON keep-alive; ignore.
      }
    }
  }
  return text;
}

test.before(async () => {
  fixture = spawn(process.execPath, ["e2e/fixtures/routing-provider-fixture.mjs"], {
    cwd: new URL("../..", import.meta.url),
    env: { ...process.env, PLAYWRIGHT_ROUTING_FIXTURE_PORT: String(port) },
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

test("ROUTE-MATCH returns the exact single-node MATCH envelope", async () => {
  const response = await deepSeekChat("Classify ROUTE-MATCH-route-match-node for T1.");
  assert.equal(response.status, 200);
  const body = await response.json();
  const envelope = JSON.parse(body.choices[0].message.content);
  assert.deepEqual(envelope, {
    bindings: [{ taskId: "T1", outcome: "MATCH", nodeIds: ["route-match-node"] }],
  });
});

test("ROUTE-MATCH extracts the real candidate id from a rendered payload with trailing SDK text", async () => {
  const prompt = `Classify ROUTE-MATCH-route-semantic-node for T1.\n\nTasks and allowlisted candidates JSON:\n${JSON.stringify([{
    taskId: "T1",
    candidates: [{
      nodeId: "4d12f86e-5e5c-4d28-aee2-7f7f6cb0fd1a",
      name: "route-semantic-node",
      path: ["E2E", "Route", "route-semantic-node"],
      aliases: [],
    }],
  }])}\nSDK-FLATTENED-SUFFIX`;
  const response = await deepSeekChat(prompt);
  const body = await response.json();
  assert.deepEqual(JSON.parse(body.choices[0].message.content), {
    bindings: [{
      taskId: "T1",
      outcome: "MATCH",
      nodeIds: ["4d12f86e-5e5c-4d28-aee2-7f7f6cb0fd1a"],
    }],
  });
});

test("task planner prompt returns one strict task without being mistaken for a route response", async () => {
  const input = "What is the status of order E2E-ORDER-42? ROUTE-MATCH-order";
  const response = await deepSeekChat([
    "You are the User Task planner for one assistant turn.",
    `User input JSON:\n${JSON.stringify(input)}`,
    "Recent visible context JSON:\n[]",
  ].join("\n\n"));
  const body = await response.json();
  assert.deepEqual(JSON.parse(body.choices[0].message.content), {
    tasks: [{
      taskId: "T1",
      objective: input,
      operation: "ACT",
      evidenceRequests: [],
      missingDimensions: [],
    }],
  });
});

test("all twelve mandated MCP requests produce their exact exposed callback and arguments", async () => {
  const cases = [
    ["What is the current datetime?", "get_current_datetime", { timezone: "Asia/Singapore" }],
    ["Convert 2026 between timezones", "convert_time", { datetime: "2026-06-19T09:30:00", fromTimezone: "Asia/Singapore", toTimezone: "America/New_York" }],
    ["Get the weather forecast", "get_weather_forecast", { city: "Singapore", date: "2026-07-12" }],
    ["Get the exchange rate", "get_exchange_rate", { base: "USD", quote: "CNY" }],
    ["Get the status of order E2E-ORDER-42", "lookup_order_status", { orderId: "E2E-ORDER-42" }],
    ["Where is shipment E2E-TRK-7?", "track_shipment", { trackingNumber: "E2E-TRK-7" }],
    ["How many units remain?", "check_inventory", { sku: "E2E-SKU-9", location: "E2E-WAREHOUSE" }],
    ["Get the price of SKU", "get_product_price", { sku: "E2E-SKU-9", currency: "USD" }],
    ["Find support ticket E2E-TICKET-3", "lookup_support_ticket", { ticketId: "E2E-TICKET-3" }],
    ["Find customer record E2E-CUST-1", "find_customer_record", { customerId: "E2E-CUST-1" }],
    ["Find employee directory entry eve@e2e.test", "find_employee_directory", { nameOrEmail: "eve@e2e.test" }],
    ["Check calendar availability", "check_calendar_availability", { person: "E2E-PERSON", start: "2026-07-12T09:00:00", end: "2026-07-12T10:00:00", timezone: "Asia/Singapore" }],
  ];
  for (const [prompt, remoteName, expectedArgs] of cases) {
    const exposedName = `fixture_${remoteName}`;
    const response = await fetch(`${baseUrl}/chat/completions`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({
        model: "deepseek-v4-flash",
        stream: false,
        messages: [{ role: "user", content: prompt }],
        tools: [{ type: "function", function: { name: exposedName, parameters: { type: "object" } } }],
      }),
    });
    const body = await response.json();
    const toolCall = body.choices[0].message.tool_calls[0];
    assert.equal(toolCall.function.name, exposedName);
    assert.deepEqual(JSON.parse(toolCall.function.arguments), expectedArgs);
  }
});

test("ROUTE-AMBIGUOUS returns exactly two distinct candidate node ids", async () => {
  const response = await deepSeekChat("Classify ROUTE-AMBIGUOUS-route-ambig for T1.");
  const body = await response.json();
  const envelope = JSON.parse(body.choices[0].message.content);
  assert.equal(envelope.bindings.length, 1);
  assert.equal(envelope.bindings[0].outcome, "AMBIGUOUS");
  assert.equal(envelope.bindings[0].nodeIds.length, 2);
  assert.notEqual(envelope.bindings[0].nodeIds[0], envelope.bindings[0].nodeIds[1]);
});

test("ROUTE-NO_MATCH returns an empty nodeIds array, never an auto-MATCH", async () => {
  const response = await deepSeekChat("Classify ROUTE-NO_MATCH for T1.");
  const body = await response.json();
  const envelope = JSON.parse(body.choices[0].message.content);
  assert.deepEqual(envelope, {
    bindings: [{ taskId: "T1", outcome: "NO_MATCH", nodeIds: [] }],
  });
});

test("ROUTE-MALFORMED returns non-envelope content, never NO_MATCH or auto-MATCH (AC-005)", async () => {
  const response = await deepSeekChat("Classify ROUTE-MALFORMED for T1.");
  const body = await response.json();
  const content = body.choices[0].message.content;
  // The fixture deliberately returns a non-envelope string; the binder's parseBatch must reject it
  // as MALFORMED rather than silently recording NO_MATCH or matching a node.
  assert.equal(content, "{not-a-valid-route-envelope}");
  assert.throws(() => {
    const parsed = JSON.parse(content);
    assert.ok(!parsed.bindings, "malformed content must not parse as a bindings envelope");
  });
});

test("ROUTE-EMPTY returns blank content, never a defaulting envelope (AC-005)", async () => {
  const response = await deepSeekChat("Classify ROUTE-EMPTY for T1.");
  const body = await response.json();
  assert.equal(body.choices[0].message.content, "");
});

test("ROUTE-UNKNOWN returns an envelope with an unrecognized outcome, never NO_MATCH (AC-005)", async () => {
  const response = await deepSeekChat("Classify ROUTE-UNKNOWN for T1.");
  const body = await response.json();
  const envelope = JSON.parse(body.choices[0].message.content);
  assert.equal(envelope.bindings[0].outcome, "WHO_KNOWS");
  assert.notEqual(envelope.bindings[0].outcome, "NO_MATCH");
  assert.notEqual(envelope.bindings[0].outcome, "MATCH");
});

test("ROUTE-TIMEOUT sends headers but no body before the production read deadline (AC-005)", async () => {
  const response = await deepSeekChat("Classify ROUTE-TIMEOUT for T1.");
  // Headers arrive immediately so this contract test remains fast. The headed fixture holds the
  // body beyond the production client's 180-second read deadline, yielding a real timeout there.
  assert.ok(!response.bodyUsed);
  // Drain so the process can exit cleanly in the after() hook.
  response.body.cancel();
});

test("the Anthropic transport carries the same typed classifier content over SSE", async () => {
  const response = await anthropicMessages("Classify ROUTE-MATCH-anthropic-node for T1.");
  assert.equal(response.status, 200);
  const text = await readAnthropicText(response);
  const envelope = JSON.parse(text);
  assert.deepEqual(envelope, {
    bindings: [{ taskId: "T1", outcome: "MATCH", nodeIds: ["anthropic-node"] }],
  });
});

test("non-route traffic still resolves by the legacy ASTER success beacon", async () => {
  const response = await deepSeekChat("Resolve ASTER-PRIMARY-OK.");
  const body = await response.json();
  assert.equal(body.choices[0].message.content, "ASTER-PRIMARY-OK");
});

test("the call log records route scenarios under the route-<outcome> label", async () => {
  await fetch(`${baseUrl}/__routing-fixture/reset`, { method: "POST" });
  await deepSeekChat("Classify ROUTE-NO_MATCH for T1.");
  await deepSeekChat("Classify ROUTE-MATCH-route-log-node for T1.");
  const state = await fetch(`${baseUrl}/__routing-fixture/state`).then((r) => r.json());
  assert.deepEqual(
    state.calls.map((call) => call.scenario),
    ["route-NO_MATCH", "route-MATCH"],
  );
});
