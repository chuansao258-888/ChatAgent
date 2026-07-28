import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const runner = fileURLToPath(new URL("./run-irn-gate-a.mjs", import.meta.url));
const stableTreeShape = {
  nodeCount: 3,
  enabledNodeCount: 3,
  rootCount: 1,
  leafCount: 1,
  leafKindCounts: { KB: 0, TOOL: 0, SYSTEM: 1, CLARIFY: 0 },
  kbBoundLeafCount: 0,
  toolConfiguredLeafCount: 0,
};

// Sanitized structural values copied from the retained C1-C3 diagnostic records.
const retainedColdShapes = [
  retainedRun("IRN-C1", 1, 2, 0, 0, 1),
  retainedRun("IRN-C2", 0, 1, 1, 1, 0),
  retainedRun("IRN-C3", 1, 0, 0, 0, 1),
];

test("enables the Java owner category for every structural emission parsed by Gate A", () => {
  const runnerSource = readFileSync(runner, "utf8");
  const applicationSource = fileURLToPath(new URL(
    "../../chatagent/bootstrap/src/main/java/com/yulong/chatagent/intent/application/",
    import.meta.url,
  ));
  const expectedOwners = new Map([
    ["Turn route structural shape:", "IntentStructuralDiagnostics"],
    ["Route bind structural shape:", "IntentNodeRouteBinder"],
    ["Turn route final branch: branch=", "ConversationTurnPreparationService"],
  ]);
  const parsedEmissions = [...runnerSource.matchAll(/matches\(text, \/([^/]+)\/g/g)]
    .map((match) => match[1].split("(")[0].trimEnd());
  const enabledCategories = new Set(
    [...runnerSource.matchAll(/--logging\.level\.([\w.]+)=DEBUG/g)].map((match) => match[1]),
  );

  assert.deepEqual(new Set(parsedEmissions), new Set(expectedOwners.keys()));
  for (const emission of parsedEmissions) {
    const owner = expectedOwners.get(emission);
    const ownerSource = readFileSync(`${applicationSource}${owner}.java`, "utf8");
    const packageName = ownerSource.match(/^package ([\w.]+);/m)?.[1];
    const className = ownerSource.match(/\bclass (\w+)/)?.[1];
    assert.equal(className, owner, `${emission} owner mapping names the wrong Java class`);
    const fqcn = `${packageName}.${className}`;
    assert.ok(enabledCategories.has(fqcn), `${emission} is parsed without enabling ${fqcn}`);
    assert.match(ownerSource, new RegExp(`LoggerFactory\\.getLogger\\(${owner}\\.class\\)`));
    assert.ok(ownerSource.includes(emission), `${owner} does not emit ${emission}`);
  }
});

test("classifies the retained cold shapes as upstream planner variation", () => {
  const result = classify(retainedColdShapes);

  assert.equal(result.value, "UPSTREAM_PLAN_SHAPE_VARIATION");
  assert.deepEqual(result.evidenceRunIds, ["IRN-C1", "IRN-C2", "IRN-C3"]);
});

test("classifies fully stable shapes and final branches as not reproduced", () => {
  const runs = ["S1", "S2", "S3"].map((runId) => ({
    ...structuredClone(retainedColdShapes[0]),
    runId,
  }));

  assert.equal(classify(runs).value, "NOT_REPRODUCED_IN_MATRIX");
});

test("classifies stable shapes with different final branches as downstream variation", () => {
  const runs = ["D1", "D2", "D3"].map((runId, index) => ({
    ...structuredClone(retainedColdShapes[0]),
    runId,
    finalBranch: index === 1 ? "SYSTEM_RESPONSE" : "CLARIFICATION",
  }));

  assert.equal(classify(runs).value, "DOWNSTREAM_CLARIFICATION_VARIATION");
});

function retainedRun(
  runId,
  evidenceRequestCount,
  missingDimensionCount,
  candidateCount,
  exactMatchCount,
  noCompatibleCount,
) {
  return {
    runId,
    result: "FAILED",
    plannerSuccess: true,
    binderReached: true,
    plannerShape: {
      taskCount: 1,
      operationCounts: { QA: 1 },
      evidenceSourceCounts: { KNOWLEDGE_BASE: evidenceRequestCount },
      evidenceRequestCount,
      missingDimensionCount,
    },
    treeShape: structuredClone(stableTreeShape),
    binderShape: {
      candidateCount,
      exactMatchCount,
      noCompatibleCount,
      classifierTaskCount: 0,
      catalogQuality: "VALID",
      catalogFindingCount: 0,
      failure: "NONE",
      matchCount: 0,
      ambiguousCount: 0,
      noMatchCount: 0,
    },
    finalBranch: "CLARIFICATION",
  };
}

function classify(runs) {
  const child = spawnSync(process.execPath, [runner, "--classify-only"], {
    encoding: "utf8",
    input: JSON.stringify(runs),
  });
  assert.equal(child.status, 0, child.stderr);
  return JSON.parse(child.stdout);
}
