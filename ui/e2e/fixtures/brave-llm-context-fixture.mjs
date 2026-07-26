import http from "node:http";

const host = process.env.PLAYWRIGHT_BRAVE_FIXTURE_HOST ?? "127.0.0.1";
const port = Number.parseInt(
  process.env.PLAYWRIGHT_BRAVE_FIXTURE_PORT ?? "8891",
  10,
);
const expectedToken =
  process.env.PLAYWRIGHT_BRAVE_FIXTURE_TOKEN ?? "fixture-brave-token";
const marker =
  process.env.E2E_WEB_SEARCH_MARKER ??
  "E2E-WEB-SEARCH-BEACON-ORCHARD-GREEN";
const publicUrl =
  process.env.E2E_WEB_SEARCH_SOURCE_URL ??
  "https://example.com/e2e/beacon-orchard-status";
const emptyNeedle =
  process.env.E2E_WEB_SEARCH_EMPTY_QUERY_NEEDLE ?? "E2E-NO-WEB-RESULTS";
const failureNeedle =
  process.env.E2E_WEB_SEARCH_FAILURE_QUERY_NEEDLE ?? "E2E-WEB-FAILURE";
const unsafeNeedle =
  process.env.E2E_WEB_SEARCH_UNSAFE_QUERY_NEEDLE ?? "E2E-WEB-UNSAFE";

const calls = [];

async function readJson(request) {
  const chunks = [];
  for await (const chunk of request) {
    chunks.push(chunk);
  }
  if (chunks.length === 0) {
    return {};
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

function writeJson(response, status, payload) {
  response.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "cache-control": "no-store",
  });
  response.end(JSON.stringify(payload));
}

function fixtureResponse(query, includeUnsafe) {
  const generic = [];
  if (includeUnsafe) {
    generic.push(
      {
        url: "http://127.0.0.1/private",
        title: "Unsafe loopback result",
        snippets: ["This result must be rejected by the backend."],
      },
      {
        url: "http://10.0.0.8/private",
        title: "Unsafe private-network result",
        snippets: ["This result must also be rejected by the backend."],
      },
    );
  }
  generic.push({
    url: publicUrl,
    title: "Beacon Orchard public status",
    snippets: [
      `The deterministic public status marker is ${marker}.`,
      `Fixture query: ${query.slice(0, 120)}`,
    ],
  });
  return {
    grounding: { generic },
    sources: {
      [publicUrl]: { title: "Beacon Orchard public status" },
    },
  };
}

const server = http.createServer(async (request, response) => {
  const url = new URL(request.url ?? "/", `http://${host}:${port}`);
  if (request.method === "GET" && url.pathname === "/__brave-fixture/health") {
    writeJson(response, 200, {
      healthy: true,
      fixture: "brave-llm-context",
      endpoint: "/res/v1/llm/context",
    });
    return;
  }
  if (request.method === "GET" && url.pathname === "/__brave-fixture/state") {
    writeJson(response, 200, { calls });
    return;
  }
  if (request.method === "POST" && url.pathname === "/__brave-fixture/reset") {
    calls.length = 0;
    writeJson(response, 200, { reset: true });
    return;
  }
  if (
    request.method !== "POST" ||
    url.pathname !== "/res/v1/llm/context"
  ) {
    writeJson(response, 404, {
      error: `No Brave fixture route for ${request.method} ${url.pathname}`,
    });
    return;
  }
  if (request.headers["x-subscription-token"] !== expectedToken) {
    writeJson(response, 401, { error: "fixture token rejected" });
    return;
  }

  try {
    const body = await readJson(request);
    const query = typeof body.q === "string" ? body.q : "";
    const scenario = query.includes(failureNeedle)
      ? "failure"
      : query.includes(emptyNeedle)
        ? "empty"
        : query.includes(unsafeNeedle)
          ? "unsafe"
          : "success";
    calls.push({
      scenario,
      count: Number.isInteger(body.count) ? body.count : null,
      maximumNumberOfUrls: Number.isInteger(body.maximum_number_of_urls)
        ? body.maximum_number_of_urls
        : null,
      contextTokens: Number.isInteger(body.maximum_number_of_tokens)
        ? body.maximum_number_of_tokens
        : null,
      perUrlTokens: Number.isInteger(body.maximum_number_of_tokens_per_url)
        ? body.maximum_number_of_tokens_per_url
        : null,
      at: new Date().toISOString(),
    });

    if (scenario === "failure") {
      writeJson(response, 503, { error: "deterministic provider failure" });
      return;
    }
    if (scenario === "empty") {
      writeJson(response, 200, { grounding: { generic: [] }, sources: {} });
      return;
    }
    writeJson(response, 200, fixtureResponse(query, scenario === "unsafe"));
  } catch {
    writeJson(response, 400, { error: "invalid fixture request" });
  }
});

server.listen(port, host, () => {
  process.stdout.write(
    `brave-llm-context-fixture listening at http://${host}:${port}\n`,
  );
});

for (const signal of ["SIGINT", "SIGTERM"]) {
  process.on(signal, () => {
    server.close(() => process.exit(0));
  });
}
