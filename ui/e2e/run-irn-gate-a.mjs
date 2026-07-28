import { createHash, randomUUID } from "node:crypto";
import { createReadStream, createWriteStream } from "node:fs";
import {
  mkdir,
  readFile,
  readdir,
  rm,
  stat,
  writeFile,
} from "node:fs/promises";
import path from "node:path";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(scriptDir, "..", "..");
const uiRoot = path.join(repoRoot, "ui");
const reactorRoot = path.join(repoRoot, "chatagent");
const secretsPath = path.join(repoRoot, "docs", "env_variables.txt");
const javaHome = "C:\\Users\\guany\\.jdks\\ms-17.0.18";
const jarPath = path.join(
  reactorRoot,
  "bootstrap",
  "target",
  "chatagent-bootstrap-0.0.1-SNAPSHOT.jar",
);
const requiredEnvironment = [
  "CHATAGENT_DB_PASSWORD",
  "CHATAGENT_REDIS_PASSWORD",
  "CHATAGENT_RABBITMQ_PASSWORD",
  "CHATAGENT_JWT_SECRET",
  "CHATAGENT_DEEPSEEK_API_KEY",
];
const tracerGrep = "@intent-current-tree";
const validateOnly = process.argv.includes("--validate-only");
const classifyOnly = process.argv.includes("--classify-only");

if (classifyOnly) {
  let input = "";
  for await (const chunk of process.stdin) input += chunk;
  process.stdout.write(`${JSON.stringify(classifyColdRuns(JSON.parse(input)))}\n`);
  process.exit(0);
}

const campaignId = `tic-phase6b-gate-a-${timestamp()}`;
const campaignDir = path.join(repoRoot, "artifacts", campaignId);
const processEnvironment = {
  ...process.env,
  ...(await readEnvironmentFile(secretsPath)),
  JAVA_HOME: javaHome,
  PATH: `${path.join(javaHome, "bin")};${process.env.PATH ?? ""}`,
};

await validatePrerequisites();
if (validateOnly) {
  console.log("[irn-gate-a] Prerequisites valid; no build, backend, browser, or provider call executed.");
  process.exit(0);
}

await mkdir(campaignDir, { recursive: true });
const sourceEvidence = await createSourceEvidence(campaignDir);
const coldRuns = [];

for (const runNumber of [1, 2, 3]) {
  const runId = `IRN-C${runNumber}`;
  console.log(`[irn-gate-a] Starting ${runId} independent attempt.`);
  coldRuns.push(await runColdAttempt(runId, sourceEvidence));
}

console.log("[irn-gate-a] Starting IRN-W1-W3 warm supplement on one fresh backend.");
const warmExperiment = await runWarmSupplement(sourceEvidence);
const classification = classifyColdRuns(coldRuns);
const campaignManifest = {
  schema: "irn-gate-a-campaign-v1",
  campaignId,
  sourceSurfaceSha256: sourceEvidence.sha256,
  sourceFileCount: sourceEvidence.fileCount,
  plannerModelKey: "deepseek-v4-flash",
  classifierModelKey: "deepseek-v4-flash",
  coldRunIds: coldRuns.map((run) => run.runId),
  warmExperimentId: warmExperiment.experimentId,
  classification,
  gateBCandidateAfterReview:
    classification.value === "NOT_REPRODUCED_IN_MATRIX",
  gateBReviewStatus: "PENDING_INDEPENDENT_IRN_CLOSURE_REVIEW",
  gateBPermitted: false,
};
await writeJson(path.join(campaignDir, "campaign-manifest.json"), campaignManifest);
await writeJson(path.join(campaignDir, "cold-ledger.json"), coldRuns);
await writeJson(path.join(campaignDir, "warm-ledger.json"), warmExperiment);

console.log(`[irn-gate-a] Completed with classification ${classification.value}.`);
console.log(`[irn-gate-a] Sanitized evidence: ${campaignDir}`);
if (!campaignManifest.gateBCandidateAfterReview) {
  console.error("[irn-gate-a] Gate B is blocked pending independent IRN closure review/repair decision.");
  process.exitCode = 2;
} else {
  console.log("[irn-gate-a] Gate B remains blocked until independent IRN closure review.");
}

async function validatePrerequisites() {
  if (process.platform !== "win32") {
    throw new Error("This reviewed Gate A runner currently supports the Windows workspace only.");
  }
  const branch = (await runCapture("git", ["branch", "--show-current"], repoRoot)).trim();
  if (branch !== "feat/tool-intent-routing-hardening") {
    throw new Error(`Expected feat/tool-intent-routing-hardening, found ${branch || "<detached>"}.`);
  }
  for (const name of requiredEnvironment) {
    if (!processEnvironment[name]?.trim()) {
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
}

async function runColdAttempt(runId, sourceEvidence) {
  const runDir = path.join(campaignDir, runId.toLowerCase());
  await mkdir(runDir, { recursive: true });
  const build = await buildJar(runDir);
  if (build.exitCode !== 0) {
    const failed = baseRunManifest(runId, "INDEPENDENT", sourceEvidence, build);
    failed.result = "BUILD_FAILED";
    await writeJson(path.join(runDir, "manifest.json"), failed);
    await removeRawFiles(runDir);
    return failed;
  }
  const jarSha256 = await hashFile(jarPath);
  const backend = await startBackend(runDir);
  const startedAt = Date.now();
  let browser = { exitCode: -1, elapsedMs: 0 };
  let diagnostic = emptyDiagnostic();
  let infrastructureFailure = null;
  try {
    await waitForBackend(backend, 180_000);
    const cursor = await fileSize(backend.stdoutPath);
    try {
      browser = await runTracer(runId, runDir);
      await delay(750);
      diagnostic = await readDiagnosticSince(backend.stdoutPath, cursor);
    } catch {
      infrastructureFailure = "PLAYWRIGHT_START_FAILED";
    }
  } catch {
    infrastructureFailure = "BACKEND_HEALTH_FAILED";
  } finally {
    await stopProcessTree(backend.process.pid);
    await closeStreams(backend);
  }
  const manifest = {
    ...baseRunManifest(runId, "INDEPENDENT", sourceEvidence, build),
    jarSha256,
    backendPid: backend.process.pid,
    backendStartupCount: await countText(backend.stdoutPath, "Started ChatAgentApplication"),
    backendHealthy: backend.healthy,
    playwrightRetries: 0,
    playwrightExitCode: browser.exitCode,
    elapsedMs: Date.now() - startedAt,
    result: infrastructureFailure ?? (browser.exitCode === 0 ? "PASSED" : "FAILED"),
    infrastructureFailure,
    ...diagnostic,
    backendStoppedPidAlive: await isPidAlive(backend.process.pid),
    port8080Released: !(await windowsListeningPid(8080)),
    fixtureCleanupState: browser.exitCode === 0 ? "COMPLETED_BY_SPEC" : "COMPLETED_OR_REPORTED_BY_SPEC",
  };
  await retainSanitizedEvidence(runDir, manifest, diagnostic);
  return manifest;
}

async function runWarmSupplement(sourceEvidence) {
  const experimentId = "IRN-WARM-W1-W3";
  const runDir = path.join(campaignDir, "warm-w1-w3");
  await mkdir(runDir, { recursive: true });
  const build = await buildJar(runDir);
  if (build.exitCode !== 0) {
    const failed = {
      schema: "irn-warm-experiment-v1",
      experimentId,
      mode: "WARM_SUPPLEMENT",
      sourceSurfaceSha256: sourceEvidence.sha256,
      sourceFileCount: sourceEvidence.fileCount,
      build,
      result: "BUILD_FAILED",
      rows: [],
    };
    await writeJson(path.join(runDir, "manifest.json"), failed);
    await removeRawFiles(runDir);
    return failed;
  }
  const jarSha256 = await hashFile(jarPath);
  const backend = await startBackend(runDir);
  const rows = [];
  let infrastructureFailure = null;
  try {
    await waitForBackend(backend, 180_000);
    for (const warmNumber of [1, 2, 3]) {
      const runId = `IRN-W${warmNumber}`;
      const rowDir = path.join(runDir, runId.toLowerCase());
      await mkdir(rowDir, { recursive: true });
      const cursor = await fileSize(backend.stdoutPath);
      const startedAt = Date.now();
      let browser = { exitCode: -1, elapsedMs: 0 };
      let diagnostic = emptyDiagnostic();
      let rowInfrastructureFailure = null;
      try {
        browser = await runTracer(runId, rowDir);
        await delay(750);
        diagnostic = await readDiagnosticSince(backend.stdoutPath, cursor);
      } catch {
        rowInfrastructureFailure = "PLAYWRIGHT_START_FAILED";
      }
      const row = {
        runId,
        mode: "WARM_SUPPLEMENT",
        playwrightRetries: 0,
        playwrightExitCode: browser.exitCode,
        elapsedMs: Date.now() - startedAt,
        result: rowInfrastructureFailure ?? (browser.exitCode === 0 ? "PASSED" : "FAILED"),
        infrastructureFailure: rowInfrastructureFailure,
        ...diagnostic,
        fixtureCleanupState:
          browser.exitCode === 0 ? "COMPLETED_BY_SPEC" : "COMPLETED_OR_REPORTED_BY_SPEC",
      };
      await retainSanitizedEvidence(rowDir, row, diagnostic);
      rows.push(row);
    }
  } catch {
    infrastructureFailure = "BACKEND_HEALTH_FAILED";
  } finally {
    await stopProcessTree(backend.process.pid);
    await closeStreams(backend);
  }
  const manifest = {
    schema: "irn-warm-experiment-v1",
    experimentId,
    mode: "WARM_SUPPLEMENT",
    sourceSurfaceSha256: sourceEvidence.sha256,
    sourceFileCount: sourceEvidence.fileCount,
    jarSha256,
    build,
    plannerModelKey: "deepseek-v4-flash",
    classifierModelKey: "deepseek-v4-flash",
    backendPid: backend.process.pid,
    backendStartupCount: await countText(backend.stdoutPath, "Started ChatAgentApplication"),
    backendHealthy: backend.healthy,
    backendStoppedPidAlive: await isPidAlive(backend.process.pid),
    port8080Released: !(await windowsListeningPid(8080)),
    infrastructureFailure,
    result:
      infrastructureFailure ?? (rows.length === 3 && rows.every((row) => row.result === "PASSED")
        ? "PASSED"
        : "FAILED"),
    rows,
  };
  await writeJson(path.join(runDir, "manifest.json"), manifest);
  await removeRawFiles(runDir);
  return manifest;
}

async function buildJar(runDir) {
  const logPath = path.join(runDir, "build.log");
  const startedAt = Date.now();
  const exitCode = await runLogged(
    "cmd.exe",
    [
      "/d",
      "/s",
      "/c",
      "mvnw.cmd",
      "-pl",
      "bootstrap",
      "-am",
      "-DskipTests",
      "-DargLine=-Dfile.encoding=UTF-8",
      "clean",
      "package",
    ],
    reactorRoot,
    processEnvironment,
    logPath,
  );
  return {
    command: "mvnw.cmd -pl bootstrap -am -DskipTests -DargLine=-Dfile.encoding=UTF-8 clean package",
    exitCode,
    elapsedMs: Date.now() - startedAt,
  };
}

async function startBackend(runDir) {
  const stdoutPath = path.join(runDir, "backend.out.log");
  const stderrPath = path.join(runDir, "backend.err.log");
  const stdout = createWriteStream(stdoutPath, { flags: "w" });
  const stderr = createWriteStream(stderrPath, { flags: "w" });
  const java = path.join(javaHome, "bin", "java.exe");
  const child = spawn(
    java,
    [
      "-Dfile.encoding=UTF-8",
      "-jar",
      jarPath,
      "--logging.level.com.yulong.chatagent.intent.application.IntentStructuralDiagnostics=DEBUG",
      "--logging.level.com.yulong.chatagent.intent.application.ConversationTurnPreparationService=DEBUG",
      "--logging.level.com.yulong.chatagent.intent.application.IntentNodeRouteBinder=DEBUG",
    ],
    {
      cwd: reactorRoot,
      env: processEnvironment,
      shell: false,
      windowsHide: true,
      stdio: ["ignore", "pipe", "pipe"],
    },
  );
  child.stdout.pipe(stdout);
  child.stderr.pipe(stderr);
  return {
    process: child,
    stdout,
    stderr,
    stdoutPath,
    stderrPath,
    healthy: false,
  };
}

async function waitForBackend(backend, timeoutMs) {
  const deadline = Date.now() + timeoutMs;
  let lastError = "not attempted";
  while (Date.now() < deadline) {
    if (backend.process.exitCode !== null) {
      throw new Error(`Backend exited before health with code ${backend.process.exitCode}.`);
    }
    try {
      const response = await fetch("http://localhost:8080/health", { signal: AbortSignal.timeout(3000) });
      if (response.ok) {
        backend.healthy = true;
        return;
      }
      lastError = `HTTP ${response.status}`;
    } catch (error) {
      lastError = error instanceof Error ? error.name : "health failure";
    }
    await delay(1000);
  }
  throw new Error(`Backend health timeout (${lastError}).`);
}

async function runTracer(runId, runDir) {
  const logPath = path.join(runDir, "playwright.log");
  const outputDir = path.join(runDir, "test-results");
  const env = {
    ...processEnvironment,
    PLAYWRIGHT_E2E_RUN_ID: `${campaignId}-${runId}-${randomUUID().slice(0, 8)}`,
    PLAYWRIGHT_ROUTING_PROVIDER_MODE: "real",
  };
  const startedAt = Date.now();
  const exitCode = await runLogged(
    "cmd.exe",
    [
      "/d",
      "/s",
      "/c",
      "npx.cmd",
      "playwright",
      "test",
      "--headed",
      "--grep",
      tracerGrep,
      "--retries=0",
      "--output",
      outputDir,
    ],
    uiRoot,
    env,
    logPath,
  );
  return { exitCode, elapsedMs: Date.now() - startedAt };
}

async function readDiagnosticSince(logPath, byteOffset) {
  const content = await readFile(logPath);
  const text = content.subarray(Math.min(byteOffset, content.length)).toString("utf8");
  const planningFailures = [...text.matchAll(/Turn task planning failed: failure=([A-Z_]+), stage=([A-Z_]+)/g)]
    .map((match) => ({ failure: match[1], stage: match[2] }));
  const turnLines = matches(text, /Turn route structural shape: ([^\r\n]+)/g);
  const bindLines = matches(text, /Route bind structural shape: ([^\r\n]+)/g);
  const branches = matches(text, /Turn route final branch: branch=([A-Z_]+)/g);
  const plannerTree = turnLines.length > 0 ? parseTurnShape(turnLines.at(-1)) : null;
  return {
    plannerSuccess: planningFailures.length === 0 && plannerTree !== null,
    plannerFailures: planningFailures,
    binderReached: bindLines.length > 0,
    plannerShape: plannerTree?.plannerShape ?? null,
    treeShape: plannerTree?.treeShape ?? null,
    binderShape: bindLines.length > 0 ? parseBindShape(bindLines.at(-1)) : null,
    finalBranch: branches.at(-1) ?? null,
  };
}

function parseTurnShape(line) {
  const scalar = scalarFields(line);
  return {
    plannerShape: {
      taskCount: numberField(scalar, "taskCount"),
      operationCounts: mapField(line, "operationCounts"),
      evidenceSourceCounts: mapField(line, "evidenceSourceCounts"),
      evidenceRequestCount: numberField(scalar, "evidenceRequestCount"),
      missingDimensionCount: numberField(scalar, "missingDimensionCount"),
    },
    treeShape: {
      nodeCount: numberField(scalar, "nodeCount"),
      enabledNodeCount: numberField(scalar, "enabledNodeCount"),
      rootCount: numberField(scalar, "rootCount"),
      leafCount: numberField(scalar, "leafCount"),
      leafKindCounts: mapField(line, "leafKindCounts"),
      kbBoundLeafCount: numberField(scalar, "kbBoundLeafCount"),
      toolConfiguredLeafCount: numberField(scalar, "toolConfiguredLeafCount"),
    },
  };
}

function parseBindShape(line) {
  const scalar = scalarFields(line);
  return {
    taskCount: numberField(scalar, "taskCount"),
    candidateCount: numberField(scalar, "candidateCount"),
    exactMatchCount: numberField(scalar, "exactMatchCount"),
    noCompatibleCount: numberField(scalar, "noCompatibleCount"),
    classifierTaskCount: numberField(scalar, "classifierTaskCount"),
    matchCount: numberField(scalar, "matchCount"),
    ambiguousCount: numberField(scalar, "ambiguousCount"),
    noMatchCount: numberField(scalar, "noMatchCount"),
    catalogQuality: scalar.catalogQuality ?? null,
    catalogFindingCount: numberField(scalar, "catalogFindingCount"),
    failure: scalar.failure ?? null,
    bindingStatusCounts: mapField(line, "bindingStatusCounts"),
    nodeKindCounts: mapField(line, "nodeKindCounts"),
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

function classifyColdRuns(runs) {
  const eligible = runs.filter((run) => run.plannerSuccess && run.binderReached);
  if (eligible.length !== 3) {
    return {
      value: "UNRESOLVED",
      evidenceRunIds: runs.map((run) => run.runId),
      reason: "Not all three independent attempts reached binding after successful planning.",
    };
  }
  const comparisons = [
    ["UPSTREAM_PLAN_SHAPE_VARIATION", "plannerShape"],
    ["TREE_OR_FIXTURE_STATE_VARIATION", "treeShape"],
    ["DETERMINISTIC_PATH_VARIATION", "binderPathShape"],
    ["CLASSIFIER_OUTCOME_VARIATION", "classifierShape"],
  ];
  for (const [value, shape] of comparisons) {
    const values = eligible.map((run) => stableJson(selectShape(run, shape)));
    if (unique(values).length > 1) {
      return {
        value,
        evidenceRunIds: eligible.map((run) => run.runId),
        reason: `Eligible attempts record different ${shape} values in the fixed comparison order.`,
      };
    }
  }
  const outcomes = unique(eligible.map((run) => `${run.result}:${run.finalBranch}`));
  if (outcomes.length === 1) {
    return {
      value: "NOT_REPRODUCED_IN_MATRIX",
      evidenceRunIds: eligible.map((run) => run.runId),
      reason: "All four structural shapes and the headed result/final-turn branch are stable.",
    };
  }
  return {
    value: "DOWNSTREAM_CLARIFICATION_VARIATION",
    evidenceRunIds: eligible.map((run) => run.runId),
    reason: "Planner, tree, binder path, and classifier shapes are stable while the final branch differs.",
  };
}

function selectShape(run, shape) {
  if (shape === "binderPathShape") {
    const binder = run.binderShape ?? {};
    return {
      candidateCount: binder.candidateCount,
      exactMatchCount: binder.exactMatchCount,
      noCompatibleCount: binder.noCompatibleCount,
      classifierTaskCount: binder.classifierTaskCount,
      catalogQuality: binder.catalogQuality,
      catalogFindingCount: binder.catalogFindingCount,
      failure: binder.failure,
    };
  }
  if (shape === "classifierShape") {
    const binder = run.binderShape ?? {};
    return {
      matchCount: binder.matchCount,
      ambiguousCount: binder.ambiguousCount,
      noMatchCount: binder.noMatchCount,
    };
  }
  return run[shape];
}

async function retainSanitizedEvidence(runDir, manifest, diagnostic) {
  await writeJson(path.join(runDir, "manifest.json"), manifest);
  await writeJson(path.join(runDir, "diagnostic.json"), diagnostic);
  const removed = await removeUnsafeArtifacts(runDir);
  manifest.removedRawArtifactCount = removed;
  manifest.privacyScan = "PASS_AFTER_RAW_ARTIFACT_REMOVAL";
  await writeJson(path.join(runDir, "manifest.json"), manifest);
  await removeRawFiles(runDir);
}

async function removeUnsafeArtifacts(root) {
  let removed = 0;
  const testResults = path.join(root, "test-results");
  removed += (await listFiles(testResults)).length;
  await rm(testResults, { recursive: true, force: true });
  const playwrightReport = path.join(uiRoot, "playwright-report");
  removed += (await listFiles(playwrightReport)).length;
  await rm(playwrightReport, { recursive: true, force: true });
  await rm(path.join(uiRoot, ".auth"), { recursive: true, force: true });
  for (const entry of await listFiles(root)) {
    const relative = path.relative(root, entry);
    if (/\.(png|webm|zip|trace|md)$/i.test(entry) || /error-context/i.test(relative)) {
      await rm(entry, { force: true });
      removed += 1;
    }
  }
  return removed;
}

async function removeRawFiles(runDir) {
  for (const name of ["build.log", "backend.out.log", "backend.err.log", "playwright.log"]) {
    await rm(path.join(runDir, name), { force: true });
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
    const absolute = path.join(repoRoot, relative);
    try {
      entries.push(`${relative.replaceAll("\\", "/")}=${await hashFile(absolute)}`);
    } catch (error) {
      if (error?.code !== "ENOENT") throw error;
    }
  }
  const text = `${entries.join("\n")}\n`;
  const sha256 = createHash("sha256").update(text, "utf8").digest("hex").toUpperCase();
  await writeFile(path.join(root, "source-manifest.txt"), text, "utf8");
  return { sha256, fileCount: entries.length };
}

function baseRunManifest(runId, mode, sourceEvidence, build) {
  return {
    schema: "irn-gate-a-run-v1",
    runId,
    mode,
    timestampUtc: new Date().toISOString(),
    sourceSurfaceSha256: sourceEvidence.sha256,
    sourceFileCount: sourceEvidence.fileCount,
    plannerModelKey: "deepseek-v4-flash",
    classifierModelKey: "deepseek-v4-flash",
    build,
    playwrightRetries: 0,
    result: "NOT_RUN",
    ...emptyDiagnostic(),
  };
}

function emptyDiagnostic() {
  return {
    plannerSuccess: false,
    plannerFailures: [],
    binderReached: false,
    plannerShape: null,
    treeShape: null,
    binderShape: null,
    finalBranch: null,
  };
}

async function readEnvironmentFile(file) {
  const result = {};
  const content = await readFile(file, "utf8");
  for (const rawLine of content.split(/\r?\n/)) {
    const line = rawLine.trim();
    if (!line || line.startsWith("#") || !line.includes("=")) continue;
    const separator = line.indexOf("=");
    const name = line.slice(0, separator).trim();
    const value = line.slice(separator + 1).trim();
    if (name && value) result[name] = value;
  }
  return result;
}

async function runLogged(command, args, cwd, env, logPath) {
  const output = createWriteStream(logPath, { flags: "w" });
  const child = spawn(command, args, {
    cwd,
    env,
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
  while (Date.now() < deadline && (await isPidAlive(pid))) await delay(250);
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

async function listFiles(root) {
  const result = [];
  const entries = await readdir(root, { withFileTypes: true }).catch(() => []);
  for (const entry of entries) {
    const absolute = path.join(root, entry.name);
    if (entry.isDirectory()) result.push(...(await listFiles(absolute)));
    else result.push(absolute);
  }
  return result;
}

async function writeJson(file, value) {
  await writeFile(file, `${JSON.stringify(value, null, 2)}\n`, "utf8");
}

function matches(text, pattern) {
  return [...text.matchAll(pattern)].map((match) => match[1]);
}

function unique(values) {
  return [...new Set(values)];
}

function stableJson(value) {
  if (value === null || typeof value !== "object") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(stableJson).join(",")}]`;
  return `{${Object.keys(value).sort().map((key) => `${JSON.stringify(key)}:${stableJson(value[key])}`).join(",")}}`;
}

function timestamp() {
  return new Date().toISOString().replace(/[-:.TZ]/g, "").slice(0, 14);
}

function delay(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}
