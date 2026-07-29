import { createHash, randomUUID } from "node:crypto";
import { lookup } from "node:dns/promises";
import { createReadStream, createWriteStream } from "node:fs";
import {
  mkdir,
  readFile,
  readdir,
  rm,
  stat,
  writeFile,
} from "node:fs/promises";
import net from "node:net";
import path from "node:path";
import { spawn } from "node:child_process";
import { fileURLToPath, pathToFileURL } from "node:url";
import pg from "pg";

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(scriptDir, "..", "..");
const uiRoot = path.join(repoRoot, "ui");
const reactorRoot = path.join(repoRoot, "chatagent");
const secretsPath = path.join(repoRoot, "docs", "env_variables.txt");
const applicationYamlPath = path.join(
  reactorRoot,
  "bootstrap",
  "src",
  "main",
  "resources",
  "application.yaml",
);
const javaHome = "C:\\Users\\guany\\.jdks\\ms-17.0.18";
const jarPath = path.join(
  reactorRoot,
  "bootstrap",
  "target",
  "chatagent-bootstrap-0.0.1-SNAPSHOT.jar",
);
const apiBaseUrl = "http://127.0.0.1:8080";
const requiredEnvironment = [
  "CHATAGENT_DB_PASSWORD",
  "CHATAGENT_REDIS_PASSWORD",
  "CHATAGENT_RABBITMQ_PASSWORD",
  "CHATAGENT_JWT_SECRET",
  "CHATAGENT_DEEPSEEK_API_KEY",
];
const integrityOutcomes = new Set([
  "LIMITER_REJECTION",
  "AUTH_FAILURE",
  "CORRELATION_FAILURE",
  "INFRA_FAILURE",
]);
const failureOutcomes = new Set(["PLANNER_FAILURE", "HTTP_FAILURE"]);
const forbiddenArtifactKeys = new Set([
  "taskText",
  "fixedText",
  "prompt",
  "providerPayload",
  "authorization",
  "bearerToken",
  "accessToken",
  "credential",
  "apiKey",
  "nodeId",
  "nodeName",
  "nodePath",
  "rawBackendLog",
  "rawHttpBody",
  "endpointPath",
  "endpointQuery",
  "headers",
]);

export const USER_FIXTURE_SOFT_DELETE_SQL = `
  UPDATE t_user
  SET deleted = TRUE, status = 'DISABLED', updated_at = NOW()
  WHERE username = $1 AND deleted = FALSE
  RETURNING id
`;

export const INPUTS = Object.freeze([
  Object.freeze({
    id: "POS-I01-TRACER",
    category: "CURRENT_TREE_TRACER",
    text: "What is the current-tree tracer protocol for POSMTR01?",
    explicitSource: null,
  }),
  Object.freeze({
    id: "POS-I02-KB",
    category: "EXPLICIT_KNOWLEDGE_BASE",
    text: "Using the knowledge base, explain the purchase order approval policy.",
    explicitSource: "KNOWLEDGE_BASE",
  }),
  Object.freeze({
    id: "POS-I03-SESSION",
    category: "EXPLICIT_SESSION_FILE",
    text: "Using the uploaded file, summarize the quarterly risk report.",
    explicitSource: "SESSION_FILE",
  }),
  Object.freeze({
    id: "POS-I04-COMPLETE",
    category: "COMPLETE_NO_SOURCE",
    text: "Calculate the percentage change from 120 to 150 and explain the formula.",
    explicitSource: null,
  }),
  Object.freeze({
    id: "POS-I05-UNDER",
    category: "UNDER_SPECIFIED_NO_SOURCE",
    text: "Help me with the report.",
    explicitSource: null,
  }),
]);

export const MAX_REQUESTS = 25;
export const MAX_APPLICATION_CALLS = 50;
export const COMPLETION_TOKEN_CEILING = 89_600;
export const REQUEST_DEADLINE_MS = 180_000;
export const LOG_SETTLEMENT_MS = 500;
export const POST_ATTEMPT_DELAY_MS = 750;

export function buildSchedule() {
  const rows = [];
  for (let round = 0; round < 5; round += 1) {
    for (let ordinal = 0; ordinal < 5; ordinal += 1) {
      const input = INPUTS[(round + ordinal) % INPUTS.length];
      rows.push(Object.freeze({
        sampleId: `POS-R${round + 1}-O${ordinal + 1}-${input.id}`,
        inputId: input.id,
        inputHash: sha256(input.text),
        category: input.category,
        explicitSource: input.explicitSource,
        round: round + 1,
        ordinal: ordinal + 1,
      }));
    }
  }
  return Object.freeze(rows);
}

export function scheduleContract() {
  const schedule = buildSchedule();
  const plannerCallCeiling = schedule.length;
  const binderCallCeiling = schedule.length;
  const applicationCallCeiling = plannerCallCeiling + binderCallCeiling;
  if (schedule.length !== MAX_REQUESTS || applicationCallCeiling > MAX_APPLICATION_CALLS) {
    throw new Error("Frozen schedule exceeds the accepted request or application-call ceiling.");
  }
  return {
    schedule,
    scheduleHash: sha256(stableJson(schedule)),
    inputSetHash: sha256(stableJson(INPUTS.map(({ text, ...input }) => ({
      ...input,
      textHash: sha256(text),
    })))),
    plannerCallCeiling,
    binderCallCeiling,
    applicationCallCeiling,
    completionTokenCeiling: COMPLETION_TOKEN_CEILING,
  };
}

export function validateInvocationArguments(args) {
  const allowed = new Set(["--validate-only"]);
  const unsupported = args.filter((argument) => !allowed.has(argument));
  if (unsupported.length > 0) {
    throw new Error("Sampler does not support schedule changes, retries, resume, or continuation.");
  }
  return true;
}

export function correlateAttempt(logWindow, httpResult) {
  if (httpResult.status === 429) {
    return { outcome: "LIMITER_REJECTION" };
  }
  if (httpResult.status === 401 || httpResult.status === 403) {
    return { outcome: "AUTH_FAILURE" };
  }

  const planningFailures = [...logWindow.matchAll(
    /Turn task planning failed: failure=([A-Z_]+), stage=([A-Z_]+)/g,
  )].map((match) => ({ failure: match[1], stage: match[2] }));
  const shapeLines = [...logWindow.matchAll(/Turn route structural shape: ([^\r\n]+)/g)]
    .map((match) => match[1]);
  const terminalCount = planningFailures.length + shapeLines.length;

  if (terminalCount > 1 || (planningFailures.length > 0 && shapeLines.length > 0)) {
    return { outcome: "CORRELATION_FAILURE", correlationReason: "MULTIPLE_OR_CONFLICTING" };
  }
  if (planningFailures.length === 1) {
    return { outcome: "PLANNER_FAILURE", ...planningFailures[0] };
  }
  if (shapeLines.length === 1) {
    return { outcome: "PLANNER_SHAPE", plannerShape: parseTurnShape(shapeLines[0]) };
  }
  if (httpResult.kind === "TIMEOUT" || httpResult.kind === "TRANSPORT_FAILURE" || !httpResult.ok) {
    return { outcome: "HTTP_FAILURE", transportKind: httpResult.kind };
  }
  return { outcome: "CORRELATION_FAILURE", correlationReason: "ZERO_TERMINAL_EVENT" };
}

export function classifyCampaign(attempts, campaignInfrastructureFailure = null) {
  if (campaignInfrastructureFailure) {
    const s1 = { value: "UNRESOLVED", reason: "MEASUREMENT_PATH_INTEGRITY_FAILURE" };
    return { s1, s2: classifyS2(attempts, s1.value) };
  }
  const s1 = classifyS1(attempts);
  return { s1, s2: classifyS2(attempts, s1.value) };
}

export function deriveCampaignEvidence(attempts, campaignInfrastructureFailure = null) {
  const retainedAttempts = attempts.map((attempt) => {
    const isMisattributedCleanupFailure = campaignInfrastructureFailure === "FIXTURE_CLEANUP_FAILED"
      && attempt.outcome === "INFRA_FAILURE"
      && attempt.infrastructureFailure === "FIXTURE_CLEANUP_FAILED"
      && attempt.plannerShape;
    if (!isMisattributedCleanupFailure) return { ...attempt };
    const { infrastructureFailure: _discarded, ...retained } = attempt;
    return { ...retained, outcome: "PLANNER_SHAPE" };
  });
  const classifications = classifyCampaign(retainedAttempts, campaignInfrastructureFailure);
  return {
    attempts: retainedAttempts,
    classifications,
    report: buildReport(retainedAttempts, classifications),
  };
}

export function classifyS1(attempts) {
  const integrity = validateLedger(attempts);
  if (!integrity.valid) {
    return { value: "UNRESOLVED", reason: integrity.reason };
  }
  if (attempts.some((attempt) => integrityOutcomes.has(attempt.outcome))) {
    return { value: "UNRESOLVED", reason: "MEASUREMENT_PATH_INTEGRITY_FAILURE" };
  }

  const groups = groupByInput(attempts);
  for (const [inputId, rows] of groups) {
    const classifiable = rows.filter((row) => row.outcome === "PLANNER_SHAPE");
    const failures = rows.filter((row) => failureOutcomes.has(row.outcome));
    if (classifiable.length < 4 || failures.length > 1) {
      return { value: "UNRESOLVED", reason: `INSUFFICIENT_CLASSIFIABLE:${inputId}` };
    }
  }

  let evidenceVariation = false;
  let missingVariation = false;
  let otherShapeVariation = false;
  const details = [];
  for (const [inputId, rows] of groups) {
    const shapes = rows.filter((row) => row.outcome === "PLANNER_SHAPE")
      .map((row) => row.plannerShape);
    const input = INPUTS.find((candidate) => candidate.id === inputId);
    const evidenceValues = shapes.map((shape) => stableJson({
      evidenceSourceCounts: shape.evidenceSourceCounts,
      evidenceRequestCount: shape.evidenceRequestCount,
    }));
    const missingValues = shapes.map((shape) => shape.missingDimensionCount);
    const otherValues = shapes.map((shape) => stableJson({
      taskCount: shape.taskCount,
      operationCounts: shape.operationCounts,
    }));
    const inputEvidenceVariation = unique(evidenceValues).length > 1
      || (input?.explicitSource === null && shapes.some((shape) => shape.evidenceRequestCount > 0));
    const inputMissingVariation = unique(missingValues).length > 1;
    const inputOtherShapeVariation = unique(otherValues).length > 1;
    evidenceVariation ||= inputEvidenceVariation;
    missingVariation ||= inputMissingVariation;
    otherShapeVariation ||= inputOtherShapeVariation;
    details.push({
      inputId,
      classifiable: shapes.length,
      inputEvidenceVariation,
      inputMissingVariation,
      inputOtherShapeVariation,
    });
  }

  if (evidenceVariation && missingVariation) {
    return { value: "UNSTABLE_BOTH", details };
  }
  if (evidenceVariation) {
    return { value: "UNSTABLE_EVIDENCE_REQUESTS", details };
  }
  if (missingVariation) {
    return { value: "UNSTABLE_MISSING_DIMENSIONS", details };
  }
  if (otherShapeVariation) {
    return { value: "UNRESOLVED", reason: "OTHER_SHAPE_VARIATION", details };
  }
  return { value: "STABLE", details };
}

export function classifyS2(attempts, s1Value) {
  const tracer = attempts.filter((attempt) => attempt.inputId === "POS-I01-TRACER");
  const classifiable = tracer.filter((attempt) => attempt.outcome === "PLANNER_SHAPE");
  if (s1Value === "UNRESOLVED"
      || attempts.some((attempt) => integrityOutcomes.has(attempt.outcome))
      || classifiable.length < 4) {
    return { value: "UNRESOLVED", gateCompatible: 0, classifiable: classifiable.length, scheduled: 5 };
  }
  const compatible = classifiable.filter((attempt) => isGateCompatible(attempt.plannerShape));
  if (compatible.length !== classifiable.length) {
    return {
      value: "GATE_UNSOUND_PLANNER_DEPENDENT",
      gateCompatible: compatible.length,
      classifiable: classifiable.length,
      scheduled: 5,
      incompatibleSampleIds: classifiable
        .filter((attempt) => !isGateCompatible(attempt.plannerShape))
        .map((attempt) => attempt.sampleId),
    };
  }
  if (classifiable.length === 5) {
    return { value: "GATE_SOUND", gateCompatible: 5, classifiable: 5, scheduled: 5 };
  }
  return {
    value: "UNRESOLVED",
    gateCompatible: compatible.length,
    classifiable: classifiable.length,
    scheduled: 5,
  };
}

export function validateProviderEndpoint({ providerUrl, launchArgs = [], environment = {}, resolvedAddresses = [] }) {
  const overrideKey = Object.keys(environment).find((name) =>
    /^SPRING_AI_(DEEPSEEK|ANTHROPIC|OPENAI)_BASE_URL$/i.test(name));
  const embeddedOverride = [
    ...launchArgs,
    environment.SPRING_APPLICATION_JSON ?? "",
    environment.JAVA_TOOL_OPTIONS ?? "",
    environment._JAVA_OPTIONS ?? "",
  ].find((value) => /spring\.ai\.(deepseek|anthropic|openai)\.base-url/i.test(String(value)));
  if (overrideKey || embeddedOverride) {
    throw new Error("Provider base-url override detected; real-provider campaign refused.");
  }
  const url = new URL(providerUrl);
  if (url.protocol !== "https:") {
    throw new Error("Effective planner endpoint must use HTTPS.");
  }
  if (isPrivateHost(url.hostname)) {
    throw new Error("Effective planner endpoint host is loopback or private.");
  }
  for (const address of resolvedAddresses) {
    if (isPrivateAddress(address.address ?? address)) {
      throw new Error("Effective planner endpoint resolves to loopback or private address space.");
    }
  }
  return { providerHost: url.hostname };
}

export function validateSanitizedArtifact(value, forbiddenValues = []) {
  const inspect = (current) => {
    if (Array.isArray(current)) {
      current.forEach(inspect);
      return;
    }
    if (current && typeof current === "object") {
      for (const [key, child] of Object.entries(current)) {
        if (forbiddenArtifactKeys.has(key)) {
          throw new Error(`Forbidden artifact field: ${key}`);
        }
        inspect(child);
      }
      return;
    }
    if (typeof current === "string") {
      for (const forbidden of forbiddenValues.filter(Boolean)) {
        if (current.includes(forbidden)) {
          throw new Error("Artifact contains forbidden private value.");
        }
      }
    }
  };
  inspect(value);
  return true;
}

export async function runFixtureLifecycle({ create, verify, execute, cleanup }) {
  let fixture = null;
  try {
    fixture = await create();
    await verify(fixture);
    return await execute(fixture);
  } finally {
    if (fixture) await cleanup(fixture);
  }
}

async function main() {
  validateInvocationArguments(process.argv.slice(2));
  const validateOnly = process.argv.includes("--validate-only");
  const campaignId = `pos-phase2-${timestamp()}`;
  const campaignDir = path.join(repoRoot, "artifacts", campaignId);
  const fileEnvironment = await readEnvironmentFile(secretsPath, requiredEnvironment);
  const processEnvironment = sanitizedProcessEnvironment(fileEnvironment);
  const prerequisite = await validatePrerequisites(processEnvironment);
  const contract = scheduleContract();

  if (validateOnly) {
    console.log(
      `[pos-phase2] Prerequisites valid for ${prerequisite.providerHost}; schedule=${contract.schedule.length}; `
        + "no build, backend, browser, or provider call executed.",
    );
    return;
  }

  await mkdir(campaignDir, { recursive: true });
  const sourceEvidence = await createSourceEvidence(campaignDir);
  const build = await buildJar(campaignDir, processEnvironment);
  const attempts = [];
  let backend = null;
  let fixtureCleanupState = "NOT_CREATED";
  let infrastructureFailure = null;
  let interrupted = false;
  let activeAbortController = null;
  const onInterrupt = () => {
    interrupted = true;
    activeAbortController?.abort();
  };
  process.once("SIGINT", onInterrupt);

  try {
    if (build.exitCode !== 0) {
      infrastructureFailure = "BUILD_FAILED";
      fillRemainingInfrastructureFailures(attempts, contract.schedule, infrastructureFailure);
      return;
    }
    backend = await startBackend(campaignDir, processEnvironment);
    await waitForBackend(backend, 180_000);
    await runFixtureLifecycle({
      create: async () => registerAdminFixture(campaignId),
      verify: async (fixture) => {
        await verifyAdminFixture(processEnvironment, fixture);
        fixtureCleanupState = "PENDING";
      },
      execute: async (fixture) => {
        for (const scheduled of contract.schedule) {
          if (interrupted) {
            infrastructureFailure = "CAMPAIGN_INTERRUPTED";
            break;
          }
          const input = INPUTS.find((candidate) => candidate.id === scheduled.inputId);
          const startOffset = await fileSize(backend.stdoutPath);
          const startedAt = Date.now();
          activeAbortController = new AbortController();
          const httpResult = await callRoutePreview(input.text, fixture.accessToken, activeAbortController);
          activeAbortController = null;
          await delay(LOG_SETTLEMENT_MS);
          const endOffset = await fileSize(backend.stdoutPath);
          const logWindow = await readByteWindow(backend.stdoutPath, startOffset, endOffset);
          const correlated = correlateAttempt(logWindow, httpResult);
          const row = {
            sampleId: scheduled.sampleId,
            inputId: scheduled.inputId,
            inputHash: scheduled.inputHash,
            category: scheduled.category,
            round: scheduled.round,
            ordinal: scheduled.ordinal,
            startedAtUtc: new Date(startedAt).toISOString(),
            elapsedMs: Date.now() - startedAt,
            logStartOffset: startOffset,
            logEndOffset: endOffset,
            httpStatus: httpResult.status,
            previewStatus: httpResult.preview?.status ?? null,
            previewReasonCode: httpResult.preview?.reasonCode ?? null,
            previewTreeRoutable: httpResult.preview?.treeRoutable ?? null,
            ...correlated,
          };
          validateSanitizedArtifact(row, privateValues(processEnvironment));
          attempts.push(row);
          await writeJson(path.join(campaignDir, "attempt-ledger.json"), attempts);
          await delay(POST_ATTEMPT_DELAY_MS);
        }
        if (interrupted) {
          fillRemainingInfrastructureFailures(attempts, contract.schedule, "CAMPAIGN_INTERRUPTED");
        }
      },
      cleanup: async (fixture) => {
        try {
          await deleteAdminFixture(processEnvironment, fixture);
          fixtureCleanupState = "COMPLETED";
        } catch (error) {
          fixtureCleanupState = "FAILED";
          infrastructureFailure = "FIXTURE_CLEANUP_FAILED";
          throw error;
        }
      },
    });
  } catch {
    infrastructureFailure ??= "CAMPAIGN_INFRA_FAILURE";
    fillRemainingInfrastructureFailures(attempts, contract.schedule, infrastructureFailure);
  } finally {
    process.removeListener("SIGINT", onInterrupt);
    activeAbortController?.abort();
    if (backend) {
      await stopProcessTree(backend.process.pid);
      await closeStreams(backend);
    }

    try {
      const evidence = deriveCampaignEvidence(attempts, infrastructureFailure);
      const { classifications, report } = evidence;
      const manifest = {
      schema: "pos-phase2-campaign-v1",
      campaignId,
      sourceSurfaceSha256: sourceEvidence.sha256,
      sourceFileCount: sourceEvidence.fileCount,
      jarSha256: build.exitCode === 0 ? await hashFile(jarPath) : null,
      plannerModelKey: "deepseek-v4-flash",
      classifierModelKey: "deepseek-v4-flash",
      effectiveProviderHost: prerequisite.providerHost,
      effectiveRequestCount: evidence.attempts.length,
      plannerCallCeiling: contract.plannerCallCeiling,
      binderCallCeiling: contract.binderCallCeiling,
      applicationCallCeiling: contract.applicationCallCeiling,
      completionTokenCeiling: contract.completionTokenCeiling,
      scheduleHash: contract.scheduleHash,
      inputSetHash: contract.inputSetHash,
      backendPid: backend?.process.pid ?? null,
      backendStartupCount: backend ? await countText(backend.stdoutPath, "Started ChatAgentApplication") : 0,
      backendStoppedPidAlive: backend ? await isPidAlive(backend.process.pid) : false,
      port8080Released: !(await windowsListeningPid(8080)),
      fixtureCleanupState,
      infrastructureFailure,
      interrupted,
      result: classifications.s1.value === "UNRESOLVED" ? "UNRESOLVED" : "SETTLED",
      classifications,
      artifactHashes: {},
      privacyScan: "PENDING",
      };
      validateSanitizedArtifact(evidence.attempts, privateValues(processEnvironment));
      validateSanitizedArtifact(report, privateValues(processEnvironment));
      validateSanitizedArtifact(manifest, privateValues(processEnvironment));
      await writeJson(path.join(campaignDir, "attempt-ledger.json"), evidence.attempts);
      await writeJson(path.join(campaignDir, "report.json"), report);
      manifest.artifactHashes = {
        attemptLedger: await hashFile(path.join(campaignDir, "attempt-ledger.json")),
        report: await hashFile(path.join(campaignDir, "report.json")),
        sourceManifest: await hashFile(path.join(campaignDir, "source-manifest.txt")),
      };
      manifest.privacyScan = "PASS";
      validateSanitizedArtifact(manifest, privateValues(processEnvironment));
      await writeJson(path.join(campaignDir, "campaign-manifest.json"), manifest);
      console.log(`[pos-phase2] S1=${classifications.s1.value}; S2=${classifications.s2.value}.`);
      console.log(`[pos-phase2] Sanitized evidence: ${campaignDir}`);
    } finally {
      await removeRawFiles(campaignDir);
    }
  }
}

async function validatePrerequisites(environment) {
  if (process.platform !== "win32") {
    throw new Error("The accepted POS sampler currently supports the Windows workspace only.");
  }
  const branch = (await runCapture("git", ["branch", "--show-current"], repoRoot)).trim();
  if (branch !== "feat/tool-intent-routing-hardening") {
    throw new Error(`Expected feat/tool-intent-routing-hardening, found ${branch || "<detached>"}.`);
  }
  for (const name of requiredEnvironment) {
    if (!environment[name]?.trim()) {
      throw new Error(`Required configured environment name is empty: ${name}`);
    }
  }
  await runCapture("docker", ["version", "--format", "{{.Server.Version}}"], repoRoot);
  for (const port of [5432, 6379, 5672, 19530]) {
    if (!(await windowsListeningPid(port))) {
      throw new Error(`Required local infrastructure port is not listening: ${port}`);
    }
  }
  const occupied = await windowsListeningPid(8080);
  if (occupied) {
    throw new Error(`Port 8080 is already owned by PID ${occupied}; refusing to reuse a backend.`);
  }
  const providerUrl = await readDeepSeekBaseUrl(applicationYamlPath);
  const resolvedAddresses = await lookup(new URL(providerUrl).hostname, { all: true });
  return validateProviderEndpoint({ providerUrl, environment, resolvedAddresses });
}

async function buildJar(campaignDir, environment) {
  const logPath = path.join(campaignDir, "build.log");
  const startedAt = Date.now();
  const exitCode = await runLogged(
    "cmd.exe",
    [
      "/d", "/s", "/c", "mvnw.cmd", "-pl", "bootstrap", "-am",
      "-DargLine=-Dfile.encoding=UTF-8", "clean", "package",
    ],
    reactorRoot,
    environment,
    logPath,
  );
  return { exitCode, elapsedMs: Date.now() - startedAt };
}

async function startBackend(campaignDir, environment) {
  const stdoutPath = path.join(campaignDir, "backend.out.log");
  const stderrPath = path.join(campaignDir, "backend.err.log");
  const stdout = createWriteStream(stdoutPath, { flags: "w" });
  const stderr = createWriteStream(stderrPath, { flags: "w" });
  const child = spawn(
    path.join(javaHome, "bin", "java.exe"),
    [
      "-Dfile.encoding=UTF-8",
      "-jar",
      jarPath,
      "--logging.level.com.yulong.chatagent.intent.application.IntentStructuralDiagnostics=DEBUG",
      "--logging.level.com.yulong.chatagent.intent.application.ConversationTurnPreparationService=DEBUG",
      "--logging.level.com.yulong.chatagent.intent.application.IntentNodeRouteBinder=DEBUG",
    ],
    { cwd: reactorRoot, env: environment, shell: false, windowsHide: true, stdio: ["ignore", "pipe", "pipe"] },
  );
  child.stdout.pipe(stdout);
  child.stderr.pipe(stderr);
  return { process: child, stdout, stderr, stdoutPath, stderrPath, healthy: false };
}

async function waitForBackend(backend, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (backend.process.exitCode !== null) throw new Error("Backend exited before health.");
    try {
      const response = await fetch(`${apiBaseUrl}/health`, { signal: AbortSignal.timeout(3000) });
      if (response.ok && await response.text() === "ok") {
        backend.healthy = true;
        return;
      }
    } catch {
      // Retry until the accepted startup deadline.
    }
    await delay(1000);
  }
  throw new Error("Backend health timeout.");
}

async function registerAdminFixture(campaignId) {
  const token = sha256(campaignId).slice(0, 16).toLowerCase();
  const username = `chatagent.admin.pos${token}@example.com`;
  const password = `E2e-POS-${token}-Password1`;
  const registered = await postEnvelope("/api/auth/register", { username, password });
  return {
    username,
    password,
    accessToken: null,
    refreshCookies: registered.setCookie ? [registered.setCookie] : [],
  };
}

async function verifyAdminFixture(environment, fixture) {
  await withDbClient(environment, async (client) => {
    const result = await client.query(
      "UPDATE t_user SET role = 'admin', updated_at = NOW() WHERE username = $1 AND deleted = FALSE RETURNING id",
      [fixture.username],
    );
    if (result.rowCount !== 1) throw new Error("Generated admin promotion did not affect one row.");
  });
  const login = await postEnvelope("/api/auth/login", {
    username: fixture.username,
    password: fixture.password,
  });
  if (login.setCookie) fixture.refreshCookies.push(login.setCookie);
  const current = await getEnvelope("/api/user/me", login.data.accessToken);
  if (String(current.role).toLowerCase() !== "admin") {
    throw new Error("Generated fixture did not receive ADMIN role.");
  }
  fixture.accessToken = login.data.accessToken;
}

async function deleteAdminFixture(environment, fixture) {
  for (const cookie of fixture.refreshCookies) {
    const response = await fetch(`${apiBaseUrl}/api/auth/logout`, {
      method: "POST",
      headers: { Cookie: cookie },
    });
    if (!response.ok) throw new Error("Generated admin refresh-token cleanup failed.");
  }
  await withDbClient(environment, async (client) => {
    await client.query("BEGIN");
    try {
      const result = await client.query(USER_FIXTURE_SOFT_DELETE_SQL, [fixture.username]);
      if (result.rowCount !== 1) throw new Error("Generated admin cleanup did not affect one row.");
      await client.query("COMMIT");
    } catch (error) {
      await client.query("ROLLBACK");
      throw error;
    }
  });
}

async function callRoutePreview(taskText, accessToken, controller) {
  try {
    const response = await fetch(`${apiBaseUrl}/api/admin/assistant/intent-tree/route-preview`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${accessToken}` },
      body: JSON.stringify({ taskText }),
      signal: AbortSignal.any([controller.signal, AbortSignal.timeout(REQUEST_DEADLINE_MS)]),
    });
    const envelope = await response.json().catch(() => null);
    return {
      kind: "RESPONSE",
      status: response.status,
      ok: response.ok && envelope?.code === 200,
      preview: envelope?.data && typeof envelope.data === "object"
        ? {
            status: enumOrNull(envelope.data.status),
            reasonCode: enumOrNull(envelope.data.reasonCode),
            treeRoutable: typeof envelope.data.treeRoutable === "boolean" ? envelope.data.treeRoutable : null,
          }
        : null,
    };
  } catch (error) {
    return {
      kind: error?.name === "TimeoutError" ? "TIMEOUT" : "TRANSPORT_FAILURE",
      status: null,
      ok: false,
      preview: null,
    };
  }
}

async function postEnvelope(route, data) {
  const response = await fetch(`${apiBaseUrl}${route}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(data),
  });
  const envelope = await response.json();
  if (!response.ok || envelope.code !== 200) throw new Error("Fixture API request failed.");
  const setCookie = response.headers.get("set-cookie")?.split(";", 1)[0] ?? null;
  return { data: envelope.data, setCookie };
}

async function getEnvelope(route, accessToken) {
  const response = await fetch(`${apiBaseUrl}${route}`, {
    headers: { Authorization: `Bearer ${accessToken}` },
  });
  const envelope = await response.json();
  if (!response.ok || envelope.code !== 200) throw new Error("Fixture API request failed.");
  return envelope.data;
}

export function buildReport(attempts, classifications) {
  const counts = Object.fromEntries([
    "PLANNER_SHAPE",
    "PLANNER_FAILURE",
    "LIMITER_REJECTION",
    "AUTH_FAILURE",
    "HTTP_FAILURE",
    "CORRELATION_FAILURE",
    "INFRA_FAILURE",
  ].map((outcome) => [outcome, attempts.filter((attempt) => attempt.outcome === outcome).length]));
  const noSource = attempts.filter((attempt) => {
    const input = INPUTS.find((candidate) => candidate.id === attempt.inputId);
    return input?.explicitSource === null;
  });
  const classifiableNoSource = noSource.filter((attempt) => attempt.outcome === "PLANNER_SHAPE");
  const violations = classifiableNoSource.filter((attempt) => attempt.plannerShape.evidenceRequestCount > 0);
  return {
    schema: "pos-phase2-report-v1",
    scheduled: MAX_REQUESTS,
    retained: attempts.length,
    outcomeCounts: counts,
    noSourceRule: {
      violations: violations.length,
      classifiable: classifiableNoSource.length,
      scheduled: noSource.length,
      violationSampleIds: violations.map((attempt) => attempt.sampleId),
    },
    s1: classifications.s1,
    s2: classifications.s2,
    interpretation: "STABLE and GATE_SOUND, when present, are observations over this frozen finite sample only.",
  };
}

function validateLedger(attempts) {
  const expected = buildSchedule();
  if (attempts.length !== expected.length) return { valid: false, reason: "LEDGER_NOT_25" };
  if (unique(attempts.map((attempt) => attempt.sampleId)).length !== expected.length) {
    return { valid: false, reason: "DUPLICATE_SAMPLE_ID" };
  }
  for (let index = 0; index < expected.length; index += 1) {
    const actual = attempts[index];
    const scheduled = expected[index];
    if (actual.sampleId !== scheduled.sampleId || actual.inputId !== scheduled.inputId) {
      return { valid: false, reason: "SCHEDULE_MISMATCH" };
    }
  }
  return { valid: true };
}

function groupByInput(attempts) {
  return new Map(INPUTS.map((input) => [
    input.id,
    attempts.filter((attempt) => attempt.inputId === input.id),
  ]));
}

function isGateCompatible(shape) {
  return shape.taskCount === 1
    && shape.evidenceRequestCount === 0
    && Object.values(shape.evidenceSourceCounts ?? {}).every((count) => count === 0)
    && shape.missingDimensionCount === 0;
}

function parseTurnShape(line) {
  const scalar = scalarFields(line);
  return {
    taskCount: numberField(scalar, "taskCount"),
    operationCounts: mapField(line, "operationCounts"),
    evidenceSourceCounts: mapField(line, "evidenceSourceCounts"),
    evidenceRequestCount: numberField(scalar, "evidenceRequestCount"),
    missingDimensionCount: numberField(scalar, "missingDimensionCount"),
  };
}

function scalarFields(line) {
  const result = {};
  for (const match of line.matchAll(/(?:^|, )([a-zA-Z]+)=([^,{][^,}]*)/g)) {
    result[match[1]] = match[2].trim();
  }
  return result;
}

function mapField(line, field) {
  const match = line.match(new RegExp(`${field}=\\{([^}]*)\\}`));
  if (!match) return null;
  const result = {};
  for (const entry of match[1].split(",")) {
    const [key, value] = entry.trim().split("=", 2);
    if (key) result[key] = Number.parseInt(value, 10);
  }
  return result;
}

function numberField(fields, name) {
  const value = Number.parseInt(fields[name], 10);
  return Number.isFinite(value) ? value : null;
}

function fillRemainingInfrastructureFailures(attempts, schedule, failure) {
  for (const scheduled of schedule.slice(attempts.length)) {
    attempts.push({ ...scheduled, outcome: "INFRA_FAILURE", infrastructureFailure: failure });
  }
}

async function readDeepSeekBaseUrl(file) {
  const yaml = await readFile(file, "utf8");
  const deepseekStart = yaml.indexOf("    deepseek:");
  const anthropicStart = yaml.indexOf("    anthropic:", deepseekStart);
  const section = yaml.slice(deepseekStart, anthropicStart);
  const match = section.match(/^\s*base-url:\s*([^\s#]+)/m);
  if (!match) throw new Error("Unable to resolve canonical DeepSeek base URL.");
  return match[1];
}

function isPrivateHost(hostname) {
  const normalized = hostname.toLowerCase();
  return normalized === "localhost" || normalized.endsWith(".localhost")
    || (net.isIP(normalized) !== 0 && isPrivateAddress(normalized));
}

function isPrivateAddress(address) {
  const normalized = String(address).toLowerCase();
  if (normalized === "::1" || normalized.startsWith("fc") || normalized.startsWith("fd")
      || normalized.startsWith("fe80:")) return true;
  const mapped = normalized.match(/^::ffff:(\d+\.\d+\.\d+\.\d+)$/)?.[1];
  const ipv4 = mapped ?? (net.isIPv4(normalized) ? normalized : null);
  if (!ipv4) return false;
  const [a, b] = ipv4.split(".").map(Number);
  return a === 0 || a === 10 || a === 127 || (a === 169 && b === 254)
    || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168)
    || (a === 100 && b >= 64 && b <= 127);
}

function sanitizedProcessEnvironment(fileEnvironment) {
  const environment = { ...process.env };
  for (const name of Object.keys(environment)) {
    if (/^CHATAGENT_/i.test(name) && !requiredEnvironment.includes(name)) delete environment[name];
  }
  Object.assign(environment, fileEnvironment, {
    JAVA_HOME: javaHome,
    PATH: `${path.join(javaHome, "bin")};${process.env.PATH ?? ""}`,
  });
  return environment;
}

function privateValues(environment) {
  return requiredEnvironment.map((name) => environment[name]).filter(Boolean);
}

async function readEnvironmentFile(file, allowedNames) {
  const result = {};
  const allowed = new Set(allowedNames);
  const content = await readFile(file, "utf8");
  for (const rawLine of content.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#") || !line.includes("=")) continue;
    const separator = line.indexOf("=");
    const name = line.slice(0, separator).trim();
    const value = line.slice(separator + 1).trim();
    if (allowed.has(name) && value) result[name] = value;
  }
  return result;
}

async function withDbClient(environment, callback) {
  const rawUrl = environment.CHATAGENT_DB_URL?.trim() || "jdbc:postgresql://localhost:5432/chatagent";
  const url = new URL(rawUrl.startsWith("jdbc:") ? rawUrl.slice(5) : rawUrl);
  const { Client } = pg;
  const client = new Client({
    host: url.hostname,
    port: Number(url.port || 5432),
    database: url.pathname.replace(/^\//, "") || "chatagent",
    user: environment.CHATAGENT_DB_USERNAME?.trim() || url.username || "app",
    password: environment.CHATAGENT_DB_PASSWORD || url.password || undefined,
    connectionTimeoutMillis: 5000,
  });
  try {
    await client.connect();
    return await callback(client);
  } finally {
    await client.end().catch(() => undefined);
  }
}

async function createSourceEvidence(root) {
  const tracked = (await runCapture("git", ["ls-files"], repoRoot)).split(/\r?\n/);
  const untracked = (await runCapture("git", ["ls-files", "--others", "--exclude-standard"], repoRoot))
    .split(/\r?\n/);
  const files = unique([...tracked, ...untracked])
    .filter(Boolean)
    .filter((name) => !/(^|\/)(artifacts|target|node_modules|dist|\.auth|test-results|playwright-report)(\/|$)/.test(name))
    .filter((name) => name !== "docs/env_variables.txt")
    .filter((name) => /^(chatagent|ui)\//.test(name))
    .sort();
  const entries = [];
  for (const relative of files) {
    try {
      entries.push(`${relative.replaceAll("\\", "/")}=${await hashFile(path.join(repoRoot, relative))}`);
    } catch (error) {
      if (error?.code !== "ENOENT") throw error;
    }
  }
  const text = `${entries.join("\n")}\n`;
  const sha = sha256(text);
  await writeFile(path.join(root, "source-manifest.txt"), text, "utf8");
  return { sha256: sha, fileCount: entries.length };
}

async function readByteWindow(file, startOffset, endOffset) {
  const content = await readFile(file);
  return content.subarray(Math.min(startOffset, content.length), Math.min(endOffset, content.length))
    .toString("utf8");
}

async function removeRawFiles(campaignDir) {
  for (const name of ["build.log", "backend.out.log", "backend.err.log"]) {
    await rm(path.join(campaignDir, name), { force: true });
  }
}

async function runLogged(command, args, cwd, environment, logPath) {
  const output = createWriteStream(logPath, { flags: "w" });
  const child = spawn(command, args, {
    cwd,
    env: environment,
    shell: false,
    windowsHide: true,
    stdio: ["ignore", "pipe", "pipe"],
  });
  child.stdout.pipe(output);
  child.stderr.pipe(output);
  const exitCode = await new Promise((resolve, reject) => {
    child.once("error", reject);
    child.once("close", (code) => resolve(code ?? 1));
  });
  await new Promise((resolve) => output.end(resolve));
  return exitCode;
}

async function runCapture(command, args, cwd) {
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { cwd, shell: false, windowsHide: true });
    let stdout = "";
    let stderr = "";
    child.stdout.on("data", (chunk) => { stdout += chunk; });
    child.stderr.on("data", (chunk) => { stderr += chunk; });
    child.once("error", reject);
    child.once("close", (code) => {
      if (code === 0) resolve(stdout);
      else reject(new Error(`${command} exited ${code}: ${stderr.trim()}`));
    });
  });
}

async function closeStreams(backend) {
  await Promise.all([
    new Promise((resolve) => backend.stdout.end(resolve)),
    new Promise((resolve) => backend.stderr.end(resolve)),
  ]);
}

async function stopProcessTree(pid) {
  if (!pid || !(await isPidAlive(pid))) return;
  await runCapture("taskkill.exe", ["/PID", String(pid), "/T", "/F"], repoRoot).catch(() => "");
  const deadline = Date.now() + 15_000;
  while (Date.now() < deadline && await isPidAlive(pid)) await delay(250);
}

async function isPidAlive(pid) {
  if (!pid) return false;
  const result = await runCapture(
    "powershell.exe",
    ["-NoProfile", "-Command", `if(Get-Process -Id ${Number(pid)} -ErrorAction SilentlyContinue){'yes'}`],
    repoRoot,
  ).catch(() => "");
  return result.trim() === "yes";
}

async function windowsListeningPid(port) {
  const result = await runCapture(
    "powershell.exe",
    [
      "-NoProfile",
      "-Command",
      `$c=Get-NetTCPConnection -LocalPort ${port} -State Listen -ErrorAction SilentlyContinue; if($c){$c[0].OwningProcess}`,
    ],
    repoRoot,
  ).catch(() => "");
  return result.trim() || null;
}

async function hashFile(file) {
  const hash = createHash("sha256");
  await new Promise((resolve, reject) => {
    const stream = createReadStream(file);
    stream.on("data", (chunk) => hash.update(chunk));
    stream.once("error", reject);
    stream.once("end", resolve);
  });
  return hash.digest("hex").toUpperCase();
}

async function fileSize(file) {
  try {
    return (await stat(file)).size;
  } catch {
    return 0;
  }
}

async function countText(file, needle) {
  const text = await readFile(file, "utf8").catch(() => "");
  return text.split(needle).length - 1;
}

async function writeJson(file, value) {
  await writeFile(file, `${JSON.stringify(value, null, 2)}\n`, "utf8");
}

function enumOrNull(value) {
  return typeof value === "string" && /^[A-Z][A-Z0-9_]*$/.test(value) ? value : null;
}

function sha256(value) {
  return createHash("sha256").update(value, "utf8").digest("hex").toUpperCase();
}

function stableJson(value) {
  if (value === null || typeof value !== "object") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(stableJson).join(",")}]`;
  return `{${Object.keys(value).sort().map((key) => `${JSON.stringify(key)}:${stableJson(value[key])}`).join(",")}}`;
}

function unique(values) {
  return [...new Set(values)];
}

function timestamp() {
  return new Date().toISOString().replace(/[-:.TZ]/g, "").slice(0, 14);
}

function delay(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  await main();
}
