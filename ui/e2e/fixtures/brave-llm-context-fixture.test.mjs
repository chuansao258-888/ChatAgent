import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import test from "node:test";

const port = 18_991;
const baseUrl = `http://127.0.0.1:${port}`;
const token = "fixture-contract-token";
let fixture;

async function waitForHealth() {
  const deadline = Date.now() + 10_000;
  while (Date.now() < deadline) {
    try {
      const response = await fetch(`${baseUrl}/__brave-fixture/health`);
      if (response.ok) {
        return;
      }
    } catch {
      // Fixture process may still be binding.
    }
    await new Promise((resolve) => setTimeout(resolve, 50));
  }
  throw new Error("Brave fixture did not become healthy");
}

async function search(query) {
  return fetch(`${baseUrl}/res/v1/llm/context`, {
    method: "POST",
    headers: {
      "content-type": "application/json",
      "x-subscription-token": token,
    },
    body: JSON.stringify({
      q: query,
      count: 3,
      maximum_number_of_urls: 3,
      maximum_number_of_tokens: 4096,
      maximum_number_of_tokens_per_url: 1365,
    }),
  });
}

test.before(async () => {
  fixture = spawn(process.execPath, ["e2e/fixtures/brave-llm-context-fixture.mjs"], {
    cwd: new URL("../..", import.meta.url),
    env: {
      ...process.env,
      PLAYWRIGHT_BRAVE_FIXTURE_PORT: String(port),
      PLAYWRIGHT_BRAVE_FIXTURE_TOKEN: token,
    },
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

test("models success, empty, failure and unsafe-url Brave contracts", async () => {
  const unauthorized = await fetch(`${baseUrl}/res/v1/llm/context`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ q: "success" }),
  });
  assert.equal(unauthorized.status, 401);

  const success = await search("public status");
  assert.equal(success.status, 200);
  const successBody = await success.json();
  assert.equal(successBody.grounding.generic.length, 1);
  assert.match(successBody.grounding.generic[0].snippets[0], /BEACON-ORCHARD-GREEN/);
  assert.match(successBody.grounding.generic[0].url, /^https:\/\/example\.com\//);

  const empty = await search("E2E-NO-WEB-RESULTS");
  assert.equal(empty.status, 200);
  assert.deepEqual((await empty.json()).grounding.generic, []);

  const failure = await search("E2E-WEB-FAILURE");
  assert.equal(failure.status, 503);

  const unsafe = await search("E2E-WEB-UNSAFE");
  assert.equal(unsafe.status, 200);
  const unsafeUrls = (await unsafe.json()).grounding.generic.map((item) => item.url);
  assert.ok(unsafeUrls.some((url) => url.startsWith("http://127.0.0.1/")));
  assert.ok(unsafeUrls.some((url) => url.startsWith("http://10.")));
  assert.ok(unsafeUrls.some((url) => url.startsWith("https://example.com/")));

  const state = await fetch(`${baseUrl}/__brave-fixture/state`).then((response) =>
    response.json(),
  );
  assert.deepEqual(
    state.calls.map((call) => call.scenario),
    ["success", "empty", "failure", "unsafe"],
  );
  assert.ok(state.calls.every((call) => call.contextTokens >= 1024));
  assert.ok(state.calls.every((call) => call.perUrlTokens >= 512));
});
