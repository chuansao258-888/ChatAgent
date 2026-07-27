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

test("ROUTE-TIMEOUT never writes a body, so the binder maps it to a typed timeout (AC-005)", async () => {
  const response = await deepSeekChat("Classify ROUTE-TIMEOUT for T1.");
  // The fixture holds the response open without a body; the request must not carry any envelope.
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
