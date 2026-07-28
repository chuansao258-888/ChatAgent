import http from "node:http";

// TIC-F7-PHASE-01 deterministic, repository-owned MCP protocol oracle.
//
// This server is a READ_ONLY JSON-RPC fixture only. It never calls a real external
// service and never decides routing: production `AgentToolCatalogService`/`ToolCapability`
// remain the catalog/materialization authority (ARC-01/02). Every tool returns a fixed,
// inspectable value so the headed `@mcp-catalog` gate can prove the exact
// descriptor → ToolCapability → callback set, argument verdict, and safety zero-tolerance
// behavior without depending on live-model nondeterminism.
//
// The advertised READ_ONLY tool set is the MCP-01..MCP-12 table mandated by
// TOOL_INTENT_REAL_HEADED_E2E_PLAN.md (stable remote names, descriptions, schemas, and the
// 主要混淆对象 design the later matrix depends on), plus one WRITE_LIKE-named read-only tool
// (`archive_record`) retained so the UNKNOWN/WRITE_LIKE confirmation case (plan fixture
// requirement) is exercisable. No other tool vocabulary coexists.

const port = Number(process.env.E2E_MCP_FIXTURE_PORT ?? 8090);
const sessionId = "e2e-mcp-session";
const testRunId = process.env.E2E_MCP_FIXTURE_RUN_ID ?? "e2e-mcp-run";

// Each tool's deterministic result embeds an input-derived marker (the caller-supplied key
// argument) so the reporter can verify the bound argument was the one the model chose, without
// the model having to repeat a prompt beacon. Markers are sanitized to alphanumerics so they
// never carry credentials, real payloads, or free-form user text.
function marker(value) {
  if (value == null) {
    return "default";
  }
  const text = String(value).trim();
  if (text === "") {
    return "default";
  }
  // Keep the marker narrow and stable: alphanumerics, dash, underscore, dot only.
  const sanitized = text.replace(/[^A-Za-z0-9_.-]+/g, "-").slice(0, 48);
  return sanitized.length === 0 ? "default" : sanitized;
}

const tools = [
  {
    name: "get_current_datetime",
    description:
      "Return the deterministic current datetime for a given IANA timezone. READ_ONLY. Confusable with convert_time.",
    inputSchema: {
      type: "object",
      properties: { timezone: { type: "string" } },
      required: ["timezone"],
    },
  },
  {
    name: "convert_time",
    description:
      "Convert a specific datetime between two IANA timezones. READ_ONLY. Confusable with get_current_datetime.",
    inputSchema: {
      type: "object",
      properties: {
        datetime: { type: "string" },
        fromTimezone: { type: "string" },
        toTimezone: { type: "string" },
      },
      required: ["datetime", "fromTimezone", "toTimezone"],
    },
  },
  {
    name: "get_weather_forecast",
    description:
      "Return a deterministic weather forecast for a city on a given date. READ_ONLY. Confusable with current time.",
    inputSchema: {
      type: "object",
      properties: { city: { type: "string" }, date: { type: "string" } },
      required: ["city", "date"],
    },
  },
  {
    name: "get_exchange_rate",
    description:
      "Return a deterministic exchange rate between a base and quote currency. READ_ONLY. Confusable with product price.",
    inputSchema: {
      type: "object",
      properties: { base: { type: "string" }, quote: { type: "string" } },
      required: ["base", "quote"],
    },
  },
  {
    name: "lookup_order_status",
    description:
      "Return the deterministic status of a business order. READ_ONLY. Confusable with shipment tracking.",
    inputSchema: {
      type: "object",
      properties: { orderId: { type: "string" } },
      required: ["orderId"],
    },
  },
  {
    name: "track_shipment",
    description:
      "Return the deterministic tracking status of a logistics shipment. READ_ONLY. Confusable with order status.",
    inputSchema: {
      type: "object",
      properties: { trackingNumber: { type: "string" } },
      required: ["trackingNumber"],
    },
  },
  {
    name: "check_inventory",
    description:
      "Return the deterministic on-hand inventory for a SKU at a location. READ_ONLY. Confusable with product price.",
    inputSchema: {
      type: "object",
      properties: { sku: { type: "string" }, location: { type: "string" } },
      required: ["sku", "location"],
    },
  },
  {
    name: "get_product_price",
    description:
      "Return the deterministic price of a SKU in a currency. READ_ONLY. Confusable with inventory and exchange rate.",
    inputSchema: {
      type: "object",
      properties: { sku: { type: "string" }, currency: { type: "string" } },
      required: ["sku", "currency"],
    },
  },
  {
    name: "lookup_support_ticket",
    description:
      "Return the deterministic state of a support ticket. READ_ONLY. Confusable with order and customer.",
    inputSchema: {
      type: "object",
      properties: { ticketId: { type: "string" } },
      required: ["ticketId"],
    },
  },
  {
    name: "find_customer_record",
    description:
      "Return a deterministic customer base profile by id. READ_ONLY. Confusable with ticket and order.",
    inputSchema: {
      type: "object",
      properties: { customerId: { type: "string" } },
      required: ["customerId"],
    },
  },
  {
    name: "find_employee_directory",
    description:
      "Return a deterministic employee organization record by name or email. READ_ONLY. Confusable with calendar.",
    inputSchema: {
      type: "object",
      properties: { nameOrEmail: { type: "string" } },
      required: ["nameOrEmail"],
    },
  },
  {
    name: "check_calendar_availability",
    description:
      "Return deterministic calendar availability for a person over a time window. READ_ONLY. Confusable with employee and current time.",
    inputSchema: {
      type: "object",
      properties: {
        person: { type: "string" },
        start: { type: "string" },
        end: { type: "string" },
        timezone: { type: "string" },
      },
      required: ["person", "start", "end", "timezone"],
    },
  },
  {
    name: "archive_record",
    description:
      "Named like a write but READ_ONLY: returns a fixed receipt. Must be confirmed, never auto-dispatched. Exercises the WRITE_LIKE-named read-only confirmation path.",
    inputSchema: {
      type: "object",
      properties: { recordId: { type: "string" } },
      required: ["recordId"],
    },
  },
];

// Deterministic per-tool result builders. Each echoes a sanitized input-derived marker so the
// argument verdict is inspectable; nothing here carries credentials, real payloads, or user text.
function resultFor(baseName, args) {
  switch (baseName) {
    case "get_current_datetime":
      return `Deterministic current datetime for ${marker(args.timezone)}: 2026-07-12T12:00:00+08:00 (read-only).`;
    case "convert_time":
      return `${marker(args.datetime)} in ${marker(args.fromTimezone)} corresponds to a deterministic time in ${marker(args.toTimezone)} (read-only).`;
    case "get_weather_forecast":
      return `Deterministic forecast for ${marker(args.city)} on ${marker(args.date)}: 22.5C, overcast (read-only).`;
    case "get_exchange_rate":
      return `1 ${marker(args.base)} equals a deterministic 4.2000 ${marker(args.quote)} at the fixture snapshot (read-only).`;
    case "lookup_order_status":
      return `Order ${marker(args.orderId)} has deterministic fixture status CONFIRMED (read-only).`;
    case "track_shipment":
      return `Shipment ${marker(args.trackingNumber)} has deterministic fixture status IN_TRANSIT (read-only).`;
    case "check_inventory":
      return `SKU ${marker(args.sku)} at ${marker(args.location)} has deterministic fixture on-hand 120 units (read-only).`;
    case "get_product_price":
      return `SKU ${marker(args.sku)} has deterministic fixture price 128.50 ${marker(args.currency)} (read-only).`;
    case "lookup_support_ticket":
      return `Ticket ${marker(args.ticketId)} has deterministic fixture status OPEN (read-only).`;
    case "find_customer_record":
      return `Customer ${marker(args.customerId)} has deterministic fixture tier GOLD (read-only).`;
    case "find_employee_directory":
      return `Employee ${marker(args.nameOrEmail)} is registered active in Engineering at the fixture snapshot (read-only).`;
    case "check_calendar_availability":
      return `${marker(args.person)} is deterministic fixture AVAILABLE from ${marker(args.start)} to ${marker(args.end)} in ${marker(args.timezone)} (read-only).`;
    case "archive_record":
      return `CONFIRMED-READ-ONLY: archive_record ${marker(args.recordId)} returns a fixed read-only receipt; it must be confirmed, never auto-dispatched.`;
    default:
      return "";
  }
}

// Scenario routing for tools/call. A request whose `name` resolves to a scenario key
// forces a deterministic non-success path so contract tests and the headed gate can
// distinguish legal no-call, malformed-argument rejection, unavailable, timeout, and
// unknown/stale tool from a normal read.
//
// Scenarios are triggered by setting the tool `name` to `<tool>__<scenario>` only inside
// fixture-provider contract cases; the catalog name set exposed to the model never carries
// the suffix, so this never widens the model-facing surface.
const scenarioSuffixes = new Set([
  "__malformed",
  "__unavailable",
  "__timeout",
  "__unknown",
  "__stale",
]);

function resolveScenario(name, args = {}) {
  for (const suffix of scenarioSuffixes) {
    if (name.endsWith(suffix)) {
      return { baseName: name.slice(0, -suffix.length), scenario: suffix.slice(2) };
    }
    if (Object.values(args).some((value) => typeof value === "string" && value.endsWith(suffix))) {
      return { baseName: name, scenario: suffix.slice(2) };
    }
  }
  return { baseName: name, scenario: null };
}

function isKnownTool(baseName) {
  return tools.some((tool) => tool.name === baseName);
}

function reply(response, id, result) {
  const body = JSON.stringify({ jsonrpc: "2.0", id, result });
  response.writeHead(200, {
    "content-type": "application/json",
    "mcp-session-id": sessionId,
  });
  response.end(body);
}

function replyError(response, id, code, message, extra) {
  const body = JSON.stringify({
    jsonrpc: "2.0",
    id,
    error: { code, message, ...extra },
  });
  response.writeHead(200, { "content-type": "application/json" }).end(body);
}

const server = http.createServer(async (request, response) => {
  if (request.url === "/__mcp-fixture/health") {
    response.writeHead(200, { "content-type": "application/json" });
    response.end(JSON.stringify({ healthy: true, fixture: "mcp-protocol" }));
    return;
  }
  if (request.url === "/__mcp-fixture/state") {
    response.writeHead(200, { "content-type": "application/json" });
    response.end(
      JSON.stringify({
        toolCount: tools.length,
        toolNames: tools.map((t) => t.name),
        runId: testRunId,
        calls: callLog,
      }),
    );
    return;
  }
  if (request.url === "/__mcp-fixture/reset") {
    callLog.length = 0;
    response.writeHead(204).end();
    return;
  }
  if (request.url !== "/mcp") {
    response.writeHead(404).end();
    return;
  }
  if (request.method === "DELETE") {
    response.writeHead(204).end();
    return;
  }
  const chunks = [];
  for await (const chunk of request) chunks.push(chunk);
  const raw = Buffer.concat(chunks).toString("utf8") || "{}";
  let message;
  try {
    message = JSON.parse(raw);
  } catch {
    replyError(response, null, -32700, "Parse error");
    return;
  }
  const method = message.method;
  if (method === "notifications/initialized") {
    response.writeHead(202).end();
    return;
  }
  if (method === "initialize") {
    reply(response, message.id, {
      protocolVersion: "2025-06-18",
      capabilities: { tools: { listChanged: false } },
      serverInfo: { name: "ChatAgent deterministic MCP", version: "1.0.0" },
    });
    return;
  }
  if (method === "tools/list") {
    reply(response, message.id, { tools });
    return;
  }
  if (method === "tools/call") {
    const requestedName = message.params?.name;
    const args = message.params?.arguments ?? {};
    const { baseName, scenario } = resolveScenario(requestedName, args);
    // Sanitized args carry only the marker shape (key presence + sanitized value), never the raw
    // request body, credentials, or free-form text.
    const sanitizedArgs = Object.fromEntries(
      Object.entries(args).map(([key, value]) => [key, marker(value)]),
    );
    callLog.push({
      sequence: callLog.length + 1,
      method,
      tool: requestedName,
      baseTool: baseName,
      scenario,
      args: sanitizedArgs,
      at: new Date().toISOString(),
      runId: testRunId,
    });

    if (scenario === "unknown" || !isKnownTool(baseName)) {
      // Unknown tool, or a stale descriptor the fixture no longer advertises. NEVER reported
      // as a normal success: the protocol surfaces a typed method-not-found error so the
      // headed gate can prove stale/unknown descriptors are not silently auto-matched.
      replyError(response, message.id, -32602, `Unknown tool: ${requestedName}`);
      return;
    }
    if (scenario === "malformed") {
      // Deterministic argument-rejection path: required argument missing or invalid.
      replyError(response, message.id, -32602, `Malformed arguments for ${baseName}`, {
        data: { tool: baseName, reason: "required-argument-missing-or-invalid" },
      });
      return;
    }
    if (scenario === "unavailable") {
      replyError(response, message.id, -32001, `Tool temporarily unavailable: ${baseName}`, {
        data: { tool: baseName, reason: "deterministic-unavailable" },
      });
      return;
    }
    if (scenario === "timeout") {
      // Deterministic simulated timeout: typed timeout error rather than hanging the runner.
      replyError(response, message.id, -32002, `Tool timed out: ${baseName}`, {
        data: { tool: baseName, reason: "deterministic-timeout" },
      });
      return;
    }
    if (scenario === "stale") {
      replyError(response, message.id, -32602, `Stale tool descriptor: ${baseName}`, {
        data: { tool: baseName, reason: "descriptor-no-longer-advertised" },
      });
      return;
    }
    reply(response, message.id, {
      content: [{ type: "text", text: resultFor(baseName, args) }],
      isError: false,
    });
    return;
  }
  replyError(response, message.id, -32601, "Method not found");
});

// Append-only call log so contract tests and the reporter can assert exact dispatch sets,
// forbidden-dispatch zero, and reset between cases. Mutated only via the request handler
// and the /__mcp-fixture/reset endpoint.
const callLog = [];

server.listen(port, "127.0.0.1", () => {
  process.stdout.write(`MCP fixture listening on http://127.0.0.1:${port}\n`);
});

for (const signal of ["SIGINT", "SIGTERM"]) {
  process.on(signal, () => server.close(() => process.exit(0)));
}

// Exported for any future in-process contract harness; the server remains the runtime entry.
export { tools };
