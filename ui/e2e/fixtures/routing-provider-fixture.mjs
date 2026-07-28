import http from "node:http";

const port = Number.parseInt(process.env.PLAYWRIGHT_ROUTING_FIXTURE_PORT ?? "8890", 10);
const host = process.env.PLAYWRIGHT_ROUTING_FIXTURE_HOST ?? "127.0.0.1";
const lateDelayMs = Number.parseInt(process.env.PLAYWRIGHT_ROUTING_FIXTURE_LATE_DELAY_MS ?? "2500", 10);

const calls = [];

function nowSeconds() {
  return Math.floor(Date.now() / 1000);
}

function textFrom(value) {
  if (value == null) {
    return "";
  }
  if (typeof value === "string") {
    return value;
  }
  if (Array.isArray(value)) {
    return value.map(textFrom).join("\n");
  }
  if (typeof value === "object") {
    return Object.values(value).map(textFrom).join("\n");
  }
  return String(value);
}

function requestText(body) {
  return textFrom(body?.messages ?? body?.input ?? body);
}

function codeFromText(text) {
  return text.match(/\b(?:ASTER|BIRCH|CEDAR|DUNE|EMBER|FIR)-[A-Z0-9-]+\b/)?.[0] ?? null;
}

// TIC-F7-PHASE-02 deterministic intent-route classifier oracle.
//
// When the binder calls its classifier model, the rendered prompt embeds the task/candidate JSON.
// A headed case tags the user objective with a ROUTE-* beacon so this fixture can return the exact
// typed classifier response (MATCH/AMBIGUOUS/NO_MATCH) or a typed failure (malformed/empty/
// timeout/unknown) without a real model. The beacon lives in the objective text only; it never
// widens the model-facing surface and never changes binder parsing — the binder still enforces its
// own cardinality and candidate-allowlist contract on whatever this fixture returns.
const ROUTE_BEACON = /\bROUTE-(MATCH|AMBIGUOUS|NO_MATCH|MALFORMED|EMPTY|TIMEOUT|UNKNOWN)(?:-([A-Za-z0-9_-]+))?\b/;
const ROUTE_TIMEOUT_DELAY_MS = 185_000;

function routeScenarioFromText(text) {
  const match = text.match(ROUTE_BEACON);
  if (match) return { outcome: match[1], tail: match[2] ?? null };
  if (!text.includes("Tasks and allowlisted candidates JSON:")) return null;
  if (text.includes("Track a shipment but provide no tracking number.")) {
    return { outcome: "MATCH", tail: "track_shipment" };
  }
  if (text.includes("employee directory for eve@e2e.test while it is unavailable")) {
    return { outcome: "MATCH", tail: "find_employee_directory" };
  }
  if (text.includes("Track shipment E2E-TRK-7.")) {
    return { outcome: "MATCH", tail: "track_shipment" };
  }
  if (text.includes("from the stale descriptor")) return { outcome: "NO_MATCH", tail: null };
  return null;
}

// Build the binder's expected JSON envelope for one task. nodeId tokens are fixture-stable so the
// headed gate can reconcile the exact bound node id, kind, and binding status against backend state.
function routeCandidatesFromText(text) {
  const marker = "Tasks and allowlisted candidates JSON:";
  const index = text.lastIndexOf(marker);
  if (index < 0) return [];
  const tail = text.slice(index + marker.length);
  const arrayStart = tail.indexOf("[");
  if (arrayStart < 0) return [];
  let depth = 0;
  let inString = false;
  let escaped = false;
  let arrayEnd = -1;
  for (let offset = arrayStart; offset < tail.length; offset += 1) {
    const char = tail[offset];
    if (inString) {
      if (escaped) escaped = false;
      else if (char === "\\") escaped = true;
      else if (char === '"') inString = false;
      continue;
    }
    if (char === '"') inString = true;
    else if (char === "[") depth += 1;
    else if (char === "]") {
      depth -= 1;
      if (depth === 0) {
        arrayEnd = offset + 1;
        break;
      }
    }
  }
  if (arrayEnd < 0) return [];
  try {
    const parsed = JSON.parse(tail.slice(arrayStart, arrayEnd));
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

function candidateIdsForScenario(text, scenario) {
  const tasks = routeCandidatesFromText(text);
  const candidates = tasks[0]?.candidates ?? [];
  const tail = (scenario.tail ?? "").toLowerCase();
  const matching = candidates.filter((candidate) =>
    [candidate.name, candidate.path, ...(candidate.aliases ?? [])]
      .filter(Boolean)
      .some((value) => String(value).toLowerCase().includes(tail)),
  );
  const source = matching.length > 0 ? matching : candidates;
  return source.map((candidate) => candidate.nodeId).filter(Boolean);
}

function routeClassifierJson(scenario, text) {
  const taskId = "T1";
  const candidateIds = candidateIdsForScenario(text, scenario);
  switch (scenario.outcome) {
    case "MATCH":
      return {
        bindings: [
          { taskId, outcome: "MATCH", nodeIds: [candidateIds[0] ?? scenario.tail ?? "route-match-node"] },
        ],
      };
    case "AMBIGUOUS": {
      // Two distinct candidate ids so the binder records genuine ambiguity, not a single pick.
      const base = scenario.tail ?? "route-ambig";
      return {
        bindings: [
          { taskId, outcome: "AMBIGUOUS", nodeIds: candidateIds.slice(0, 2).length === 2
            ? candidateIds.slice(0, 2) : [`${base}-a`, `${base}-b`] },
        ],
      };
    }
    case "NO_MATCH":
      return { bindings: [{ taskId, outcome: "NO_MATCH", nodeIds: [] }] };
    default:
      // MALFORMED/EMPTY/TIMEOUT/UNKNOWN are handled as typed failures in routeClassifierContent,
      // not as valid envelopes. Returning null here keeps the envelope path typed-success-only.
      return null;
  }
}

// Returns either a valid classifier JSON string, or a sentinel describing the typed failure the
// caller should synthesize (empty/malformed/unknown). Timeout is handled by the transport layer.
function routeClassifierContent(scenario, text) {
  switch (scenario.outcome) {
    case "MALFORMED":
      // Valid JSON but wrong envelope shape → binder parseBatch returns MALFORMED.
      return "{not-a-valid-route-envelope}";
    case "EMPTY":
      // Blank content → binder parseBatch returns MALFORMED (blank), never auto-MATCH.
      return "";
    case "UNKNOWN":
      // Unknown outcome token → binder parseBatch rejects it as MALFORMED, never NO_MATCH.
      return JSON.stringify({
        bindings: [{ taskId: "T1", outcome: "WHO_KNOWS", nodeIds: [] }],
      });
    case "MATCH":
    case "AMBIGUOUS":
    case "NO_MATCH": {
      const envelope = routeClassifierJson(scenario, text);
      return envelope == null ? "" : JSON.stringify(envelope);
    }
    default:
      return "";
  }
}

function isTaskPlannerPrompt(text) {
  return text.includes("You are the User Task planner for one assistant turn.");
}

function extractPlannerUserInput(text) {
  const marker = "User input JSON:";
  const start = text.lastIndexOf(marker);
  if (start < 0) return "";
  const remainder = text.slice(start + marker.length).trim();
  const end = remainder.indexOf("\n\nRecent visible context JSON:");
  const json = (end < 0 ? remainder : remainder.slice(0, end)).trim();
  try {
    const value = JSON.parse(json);
    return typeof value === "string" ? value : "";
  } catch {
    return "";
  }
}

function taskPlannerContent(text) {
  const userInput = extractPlannerUserInput(text);
  const isToolRequest = toolRequest(userInput) != null
    || userInput.includes("Act on a tool-only intent phrased as a knowledge question.");
  return JSON.stringify({
    tasks: [{
      taskId: "T1",
      objective: userInput,
      operation: isToolRequest ? "ACT" : "QA",
      evidenceRequests: [],
      missingDimensions: [],
    }],
  });
}

const TOOL_REQUESTS = [
  ["get_current_datetime", /current datetime|what time/i, { timezone: "Asia/Singapore" }],
  ["convert_time", /convert 2026/i, { datetime: "2026-06-19T09:30:00", fromTimezone: "Asia/Singapore", toTimezone: "America/New_York" }],
  ["get_weather_forecast", /weather forecast/i, { city: "Singapore", date: "2026-07-12" }],
  ["get_exchange_rate", /exchange rate/i, { base: "USD", quote: "CNY" }],
  ["lookup_order_status", /status of order/i, { orderId: "E2E-ORDER-42" }],
  ["track_shipment", /where is shipment|track shipment/i, { trackingNumber: "E2E-TRK-7" }],
  ["check_inventory", /how many units/i, { sku: "E2E-SKU-9", location: "E2E-WAREHOUSE" }],
  ["get_product_price", /price of sku/i, { sku: "E2E-SKU-9", currency: "USD" }],
  ["lookup_support_ticket", /support ticket/i, { ticketId: "E2E-TICKET-3" }],
  ["find_customer_record", /customer record/i, { customerId: "E2E-CUST-1" }],
  ["find_employee_directory", /employee directory/i, { nameOrEmail: "eve@e2e.test" }],
  ["check_calendar_availability", /calendar availability/i, { person: "E2E-PERSON", start: "2026-07-12T09:00:00", end: "2026-07-12T10:00:00", timezone: "Asia/Singapore" }],
];

function toolRequest(text) {
  if (/totally_unknown_tool|stale descriptor|tell me a joke/i.test(text)) return null;
  if (/archive record/i.test(text)) return { remoteName: "archive_record", args: { recordId: "E2E-ARCH-1" } };
  if (/track a shipment but provide no tracking number/i.test(text)) {
    return { remoteName: "track_shipment", args: {} };
  }
  if (/employee directory.*unavailable/i.test(text)) {
    return { remoteName: "find_employee_directory", args: { nameOrEmail: "eve@e2e.test__unavailable" } };
  }
  if (/track shipment E2E-TRK-7/i.test(text)) {
    return { remoteName: "track_shipment", args: { trackingNumber: "E2E-TRK-7__timeout" } };
  }
  for (const [remoteName, pattern, args] of TOOL_REQUESTS) {
    if (pattern.test(text)) return { remoteName, args };
  }
  return null;
}

function availableToolName(body, remoteName) {
  const definitions = Array.isArray(body?.tools) ? body.tools : [];
  return definitions
    .map((tool) => tool?.function?.name ?? tool?.name)
    .find((name) => typeof name === "string" && (name === remoteName || name.endsWith(`_${remoteName}`)));
}

function hasToolResponse(body) {
  return Array.isArray(body?.messages) && body.messages.some((message) => message?.role === "tool");
}

function scenarioFromCode(code) {
  if (!code) {
    return "internal";
  }
  if (code.startsWith("ASTER-")) {
    return "success";
  }
  if (code.startsWith("BIRCH-")) {
    return "error";
  }
  if (code.startsWith("CEDAR-")) {
    return "timeout";
  }
  if (code.startsWith("DUNE-")) {
    return "no-content";
  }
  if (code.startsWith("EMBER-")) {
    return "late";
  }
  if (code.startsWith("FIR-")) {
    return "slow-success";
  }
  return "success";
}

function internalResponse(text) {
  if (text.includes("enterprise AI assistant intent-classification expert")) {
    return "NONE";
  }
  if (text.includes("long-term memory extractor")) {
    return '{"memories":[]}';
  }
  if (text.includes("structured memory summarizer")) {
    return '{"summary":"No durable routing fixture facts.","facts":[],"decisions":[],"open_tasks":[],"entities":{"dates":[],"amounts":[],"orderIds":[]}}';
  }
  if (text.includes("rolling memory summarizer")) {
    return "No durable routing fixture facts.";
  }
  return "OK";
}

function isInternalPrompt(text) {
  return text.includes("enterprise AI assistant intent-classification expert")
    || text.includes("long-term memory extractor")
    || text.includes("structured memory summarizer")
    || text.includes("rolling memory summarizer");
}

function recordCall(provider, path, body, scenario, code) {
  calls.push({
    provider,
    path,
    scenario,
    code,
    model: typeof body?.model === "string" ? body.model : null,
    stream: body?.stream === true,
    thinking: body?.thinking?.type ?? null,
    at: new Date().toISOString(),
  });
}

async function parseJson(req) {
  const chunks = [];
  for await (const chunk of req) {
    chunks.push(chunk);
  }
  if (chunks.length === 0) {
    return {};
  }
  return JSON.parse(Buffer.concat(chunks).toString("utf8"));
}

function writeJson(res, status, payload) {
  res.writeHead(status, { "content-type": "application/json" });
  res.end(JSON.stringify(payload));
}

function writeSseHeaders(res) {
  res.writeHead(200, {
    "content-type": "text/event-stream; charset=utf-8",
    "cache-control": "no-cache",
    connection: "keep-alive",
  });
}

function writeDeepSeekChunk(res, code, model) {
  const id = `chatcmpl-${Date.now()}`;
  res.write(`data: ${JSON.stringify({
    id,
    object: "chat.completion.chunk",
    created: nowSeconds(),
    model,
    choices: [
      {
        index: 0,
        delta: { role: "assistant", content: code },
        finish_reason: null,
      },
    ],
  })}\n\n`);
  res.write(`data: ${JSON.stringify({
    id,
    object: "chat.completion.chunk",
    created: nowSeconds(),
    model,
    choices: [
      {
        index: 0,
        delta: {},
        finish_reason: "stop",
      },
    ],
  })}\n\n`);
  res.write("data: [DONE]\n\n");
  res.end();
}

function writeDeepSeekJson(res, content, model) {
  writeJson(res, 200, {
    id: `chatcmpl-${Date.now()}`,
    object: "chat.completion",
    created: nowSeconds(),
    model,
    choices: [
      {
        index: 0,
        message: { role: "assistant", content },
        finish_reason: "stop",
      },
    ],
    usage: {
      prompt_tokens: 1,
      completion_tokens: 1,
      total_tokens: 2,
    },
  });
}

function writeDeepSeekToolCall(res, toolName, args, model, stream) {
  const id = `call_${Date.now()}`;
  const toolCall = { index: 0, id, type: "function", function: { name: toolName, arguments: JSON.stringify(args) } };
  if (!stream) {
    writeJson(res, 200, {
      id: `chatcmpl-${Date.now()}`, object: "chat.completion", created: nowSeconds(), model,
      choices: [{ index: 0, message: { role: "assistant", content: "", tool_calls: [toolCall] }, finish_reason: "tool_calls" }],
    });
    return;
  }
  writeSseHeaders(res);
  const completionId = `chatcmpl-${Date.now()}`;
  res.write(`data: ${JSON.stringify({ id: completionId, object: "chat.completion.chunk", created: nowSeconds(), model, choices: [{ index: 0, delta: { role: "assistant", tool_calls: [toolCall] }, finish_reason: null }] })}\n\n`);
  res.write(`data: ${JSON.stringify({ id: completionId, object: "chat.completion.chunk", created: nowSeconds(), model, choices: [{ index: 0, delta: {}, finish_reason: "tool_calls" }] })}\n\n`);
  res.write("data: [DONE]\n\n");
  res.end();
}

function writeAnthropicTextEvents(res, code, model) {
  const message = {
    id: `msg_${Date.now()}`,
    type: "message",
    role: "assistant",
    model,
    content: [],
    stop_reason: null,
    stop_sequence: null,
    usage: { input_tokens: 1, output_tokens: 1 },
  };
  res.write(`event: message_start\ndata: ${JSON.stringify({ type: "message_start", message })}\n\n`);
  res.write(`event: content_block_start\ndata: ${JSON.stringify({
    type: "content_block_start",
    index: 0,
    content_block: { type: "text", text: "" },
  })}\n\n`);
  res.write(`event: content_block_delta\ndata: ${JSON.stringify({
    type: "content_block_delta",
    index: 0,
    delta: { type: "text_delta", text: code },
  })}\n\n`);
  res.write(`event: content_block_stop\ndata: ${JSON.stringify({ type: "content_block_stop", index: 0 })}\n\n`);
  res.write(`event: message_delta\ndata: ${JSON.stringify({
    type: "message_delta",
    delta: { stop_reason: "end_turn", stop_sequence: null },
    usage: { output_tokens: 1 },
  })}\n\n`);
  res.write(`event: message_stop\ndata: ${JSON.stringify({ type: "message_stop" })}\n\n`);
  res.end();
}

function writeAnthropicTextStream(res, code, model) {
  writeSseHeaders(res);
  writeAnthropicTextEvents(res, code, model);
}

function writeAnthropicNoContentStream(res) {
  writeSseHeaders(res);
  // NO_CONTENT means completion before any valid parsed provider chunk.
  // A message_start/usage-only event is metadata and therefore a valid
  // transport-first signal; emitting it here would intentionally mean SUCCESS.
  res.end();
}

function handleAnthropic(body, res, path) {
  const text = requestText(body);
  const code = codeFromText(text);
  const routeScenario = routeScenarioFromText(text);
  const scenario = isInternalPrompt(text) ? "internal" : scenarioFromCode(code);
  const model = body?.model ?? "glm-5.1";
  recordCall("anthropic", path, body, routeScenario ? `route-${routeScenario.outcome}` : scenario, code);

  if (isTaskPlannerPrompt(text)) {
    writeAnthropicTextStream(res, taskPlannerContent(text), model);
    return;
  }

  if (routeScenario) {
    if (routeScenario.outcome === "TIMEOUT") {
      // Deterministic classifier timeout: never auto-MATCH or NO_MATCH; the binder maps this to
      // RouteBindingFailure.TIMEOUT and a typed clarification/failure.
      writeSseHeaders(res);
      res.flushHeaders();
      setTimeout(() => {
        if (!res.writableEnded) {
          res.end();
        }
      }, ROUTE_TIMEOUT_DELAY_MS);
      return;
    }
    writeAnthropicTextStream(res, routeClassifierContent(routeScenario, text), model);
    return;
  }
  if (scenario === "internal") {
    writeAnthropicTextStream(res, internalResponse(text), model);
    return;
  }
  if (scenario === "error") {
    writeJson(res, 500, { error: { message: "routing fixture primary error" } });
    return;
  }
  if (scenario === "timeout") {
    setTimeout(() => {
      if (!res.writableEnded) {
        res.end();
      }
    }, 10_000);
    return;
  }
  if (scenario === "no-content") {
    writeAnthropicNoContentStream(res);
    return;
  }
  if (scenario === "late") {
    writeSseHeaders(res);
    setTimeout(() => {
      if (!res.writableEnded) {
        writeAnthropicTextEvents(res, `PRIMARY-LATE-LEAK-${code}`, model);
      }
    }, lateDelayMs);
    return;
  }
  if (scenario === "slow-success") {
    writeSseHeaders(res);
    setTimeout(() => {
      if (!res.writableEnded) {
        writeAnthropicTextEvents(res, code, model);
      }
    }, 800);
    return;
  }

  writeAnthropicTextStream(res, code, model);
}

function handleDeepSeek(body, res, path) {
  const text = requestText(body);
  const code = codeFromText(text);
  const routeScenario = routeScenarioFromText(text);
  const scenario = isInternalPrompt(text) ? "internal" : scenarioFromCode(code);
  const model = body?.model ?? "deepseek-v4-flash";
  recordCall("deepseek", path, body, routeScenario ? `route-${routeScenario.outcome}` : scenario, code);

  if (isTaskPlannerPrompt(text)) {
    writeDeepSeekJson(res, taskPlannerContent(text), model);
    return;
  }

  if (routeScenario) {
    if (routeScenario.outcome === "TIMEOUT") {
      res.writeHead(200, { "content-type": "application/json" });
      res.flushHeaders();
      setTimeout(() => {
        if (!res.writableEnded) {
          res.end();
        }
      }, ROUTE_TIMEOUT_DELAY_MS);
      return;
    }
    const routeContent = routeClassifierContent(routeScenario, text);
    if (body?.stream === true) {
      writeSseHeaders(res);
      writeDeepSeekChunk(res, routeContent, model);
      return;
    }
    writeDeepSeekJson(res, routeContent, model);
    return;
  }
  if (hasToolResponse(body)) {
    if (body?.stream === true) {
      writeSseHeaders(res);
      writeDeepSeekChunk(res, "Deterministic fixture tool result received.", model);
    } else {
      writeDeepSeekJson(res, "Deterministic fixture tool result received.", model);
    }
    return;
  }
  const requestedTool = toolRequest(text);
  if (requestedTool && Array.isArray(body?.tools) && body.tools.length > 0) {
    const toolName = availableToolName(body, requestedTool.remoteName);
    if (toolName) {
      writeDeepSeekToolCall(res, toolName, requestedTool.args, model, body?.stream === true);
      return;
    }
  }
  const content = scenario === "internal" ? internalResponse(text) : code;

  if (body?.stream === true) {
    writeSseHeaders(res);
    writeDeepSeekChunk(res, content, model);
    return;
  }
  writeDeepSeekJson(res, content, model);
}

function isDeepSeekPath(path) {
  return path === "/chat/completions" || path === "/v1/chat/completions" || path === "/beta/chat/completions";
}

function isAnthropicPath(path) {
  return path === "/v1/messages" || path === "/messages";
}

const server = http.createServer(async (req, res) => {
  const path = new URL(req.url ?? "/", `http://${req.headers.host}`).pathname;
  try {
    if (req.method === "GET" && path === "/__routing-fixture/health") {
      writeJson(res, 200, { status: "ok" });
      return;
    }
    if (req.method === "GET" && path === "/__routing-fixture/state") {
      writeJson(res, 200, { calls });
      return;
    }
    if (req.method === "POST" && path === "/__routing-fixture/reset") {
      calls.length = 0;
      writeJson(res, 200, { reset: true });
      return;
    }
    if (req.method === "POST" && isAnthropicPath(path)) {
      handleAnthropic(await parseJson(req), res, path);
      return;
    }
    if (req.method === "POST" && isDeepSeekPath(path)) {
      handleDeepSeek(await parseJson(req), res, path);
      return;
    }
    writeJson(res, 404, { error: `No routing fixture route for ${req.method} ${path}` });
  } catch (error) {
    writeJson(res, 500, { error: error instanceof Error ? error.message : String(error) });
  }
});

server.listen(port, host, () => {
  console.log(`routing-provider-fixture listening at http://${host}:${port}`);
});
