"""Fail-closed compositor for the three PHASE-05 RAG headline metrics."""

from __future__ import annotations

import json
from collections.abc import Mapping, Sequence
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from chatagent_eval.control_analysis import oracle_citation_summary
from chatagent_eval.parameters import config_fingerprint
from chatagent_eval.reports import SAFE_RUN_ID, build_manifest, write_json_artifact

EXPECTED_RETRIEVAL_ROWS = 300
EXPECTED_HOLDOUT_ROWS = 98
EXPECTED_SOURCE_COUNT = 115
EXPECTED_FORMATS = {"PDF", "SEC_HTML", "XLSX"}
INGESTION_ROLE = ("zai", "glm-5.1")
INGESTION_CLIENT_KEY = "glm-5.1"
ANSWER_ROLE = ("zai", "glm-5.1")
JUDGE_ROLE = ("deepseek", "deepseek-chat")
RETRIEVAL_METRIC_DEFINITION = "oracle-raw-child-in-final-top3-v1"
CITATION_METRIC_DEFINITION = "actual-in-range-numeric-marker-to-oracle-raw-child-v1"
ARTIFACT_FILES = ("manifest.json", "report.json", "report.md")


def write_doc_ingestion_headline_report(
    *,
    retrieval_metrics_path: Path,
    question_manifest_path: Path,
    answer_artifact: Path,
    ragas_artifact: Path,
    ingestion_provenance_path: Path,
    output_root: Path,
    run_id: str,
    baseline_report_path: Path | None = None,
) -> Path:
    if not SAFE_RUN_ID.fullmatch(run_id):
        raise ValueError(f"unsafe run id: {run_id}")

    retrieval = _read_json(retrieval_metrics_path)
    question_manifest = _read_json(question_manifest_path)
    answer_manifest = _read_json(answer_artifact / "manifest.json")
    answer_rows = _read_jsonl(answer_artifact / "samples.jsonl")
    answer_failures = _read_jsonl(answer_artifact / "failures.jsonl")
    ragas_manifest = _read_json(ragas_artifact / "manifest.json")
    ragas_metrics = _read_json(ragas_artifact / "metrics.json")
    ragas_rows = _read_jsonl(ragas_artifact / "samples.jsonl")
    ragas_failures = _read_jsonl(ragas_artifact / "failures.jsonl")
    ingestion = _read_json(ingestion_provenance_path)

    blockers: list[dict[str, str]] = []
    _check_question_contract(question_manifest, blockers)
    _check_retrieval(retrieval, blockers)
    _check_answer(retrieval, answer_manifest, answer_rows, answer_failures, blockers)
    _check_ragas(answer_manifest, ragas_manifest, ragas_metrics, ragas_rows, ragas_failures, blockers)
    _check_ingestion(ingestion, blockers)

    roles = {
        "ingestion": {"provider": INGESTION_ROLE[0], "model": INGESTION_ROLE[1]},
        "answer": {"provider": ANSWER_ROLE[0], "model": ANSWER_ROLE[1]},
        "judge": {"provider": JUDGE_ROLE[0], "model": JUDGE_ROLE[1]},
    }
    answer_config = answer_manifest.get("config") or {}
    ragas_config = ragas_manifest.get("config") or {}
    actual_answer_role = (_canonical(answer_config.get("llmProvider")), _canonical(answer_config.get("llmModel")))
    actual_judge_role = (_canonical(ragas_config.get("judgeProvider")), _canonical(ragas_config.get("judgeModel")))
    if actual_answer_role == actual_judge_role and all(actual_answer_role):
        _block(blockers, "answer_judge_role_collision", "the answer model cannot also be the Judge")

    citation = oracle_citation_summary(answer_rows, expected_rows=EXPECTED_HOLDOUT_ROWS)
    if not citation["complete"]:
        _block(blockers, "citation_settlement_incomplete", "citation rows are incomplete or contain invalid markers")

    factual_correctness = _nested(ragas_metrics, "ragas", "factual_correctness")
    headline_values = {
        "rawChildRecallAt3": _number(retrieval.get("contextRecallAt3")),
        "ragasFactualCorrectness": _number(factual_correctness),
        "oracleCitationHitRate": _number(citation["oracleCitationHitRate"]),
    }
    if any(value is None for value in headline_values.values()):
        _block(blockers, "headline_metric_missing", "all three headline metrics must be numeric")

    identities = _metric_identities(
        retrieval=retrieval,
        question_manifest=question_manifest,
        answer_manifest=answer_manifest,
        ragas_manifest=ragas_manifest,
        ingestion=ingestion,
    )
    status = "pass" if not blockers else "fail"
    published_headlines = headline_values if status == "pass" else {}
    baseline = _read_json(baseline_report_path) if baseline_report_path else None
    comparisons = _baseline_comparisons(published_headlines, identities, baseline)

    diagnostic = {
        "retrievalRows": int(retrieval.get("queryCount") or 0),
        "answerRows": len(answer_rows),
        "answerFailures": len(answer_failures),
        "factualRows": len(ragas_rows),
        "ragasFailures": len(ragas_failures),
        "citation": citation,
        "ingestionOutcomeCounts": {
            key: ingestion.get(key)
            for key in (
                "completedSources",
                "failedSources",
                "persistedChildren",
                "childrenWithDocumentContext",
                "childrenWithContextPrefix",
                "childrenWithMatchingProvenance",
                "runWallClockElapsedMs",
            )
        },
    }
    config = {
        "expectedRetrievalRows": EXPECTED_RETRIEVAL_ROWS,
        "expectedHoldoutRows": EXPECTED_HOLDOUT_ROWS,
        "retrievalMetricsPath": str(retrieval_metrics_path.resolve()),
        "questionManifestPath": str(question_manifest_path.resolve()),
        "answerArtifact": str(answer_artifact.resolve()),
        "ragasArtifact": str(ragas_artifact.resolve()),
        "ingestionProvenancePath": str(ingestion_provenance_path.resolve()),
    }
    fingerprint = config_fingerprint(config)
    output_dir = (output_root.resolve() / run_id).resolve()
    if not output_dir.is_relative_to(output_root.resolve()):
        raise ValueError(f"run directory escapes output root: {run_id}")
    output_dir.mkdir(parents=True, exist_ok=True)

    manifest = build_manifest(
        run_id=run_id,
        suite="doc-ingestion-headline",
        mode="phase05-three-metric",
        timestamp=datetime.now(timezone.utc).isoformat(),
        git_branch=str(ingestion.get("gitBranch") or "unknown"),
        git_sha=str(ingestion.get("gitSha") or "unknown"),
        dataset_id=str(retrieval.get("runId") or "doc-ingestion-retrieval-v1"),
        dataset_hash=str(retrieval.get("datasetHash") or ""),
        config=config,
        config_fingerprint=fingerprint,
        models={key: f"{value['provider']}/{value['model']}" for key, value in roles.items()},
        artifact_files=ARTIFACT_FILES,
    )
    report = {
        "runId": run_id,
        "suite": "doc-ingestion-headline",
        "status": status,
        "headlineMetrics": published_headlines,
        "diagnostics": diagnostic,
        "blockers": blockers,
        "modelRoles": roles,
        "questionIdentity": {
            "baseHash": question_manifest.get("baseHash"),
            "splitHashes": _question_split_hashes(question_manifest),
            "totalQuestions": question_manifest.get("totalQuestions"),
            "holdoutQuestions": _nested(question_manifest, "perSplitCounts", "holdout"),
        },
        "metricIdentities": identities,
        "baselineComparisons": comparisons,
    }
    write_json_artifact(output_dir / "manifest.json", manifest)
    write_json_artifact(output_dir / "report.json", report)
    (output_dir / "report.md").write_text(_render_markdown(report), encoding="utf-8", newline="\n")
    return output_dir


def _check_question_contract(question: Mapping[str, Any], blockers: list[dict[str, str]]) -> None:
    if question.get("totalQuestions") != EXPECTED_RETRIEVAL_ROWS:
        _block(blockers, "question_count_mismatch", "targeted question manifest must contain exactly 300 questions")
    if _nested(question, "perSplitCounts", "holdout") != EXPECTED_HOLDOUT_ROWS:
        _block(blockers, "holdout_count_mismatch", "targeted question manifest must contain exactly 98 holdout questions")
    for name, value in _question_split_hashes(question).items():
        if not value:
            _block(blockers, "question_split_hash_missing", f"missing frozen {name} split hash")
    if not question.get("baseHash"):
        _block(blockers, "question_base_hash_missing", "missing frozen question-set base hash")
    if set((question.get("perFormatCounts") or {}).keys()) != EXPECTED_FORMATS:
        _block(blockers, "question_format_scope_mismatch", "question scope must be exactly PDF, SEC_HTML, and XLSX")


def _check_retrieval(retrieval: Mapping[str, Any], blockers: list[dict[str, str]]) -> None:
    if retrieval.get("acceptedSize") is not True:
        _block(blockers, "retrieval_not_accepted_size", "retrieval artifact is not an accepted-size run")
    if retrieval.get("queryCount") != EXPECTED_RETRIEVAL_ROWS:
        _block(blockers, "retrieval_row_count_mismatch", "retrieval must settle exactly 300 rows")
    if retrieval.get("topK") != 3 or _nested(retrieval, "retrievalConfig", "topK") != 3:
        _block(blockers, "retrieval_topk_mismatch", "headline retrieval must use production TopK=3")
    if _number(retrieval.get("contextRecallAt3")) is None:
        _block(blockers, "retrieval_metric_missing", "contextRecallAt3 must be numeric")
    if retrieval.get("fullyRerankedQueryCount") != EXPECTED_RETRIEVAL_ROWS:
        _block(blockers, "retrieval_rerank_incomplete", "all 300 retrieval rows must complete the configured reranker")
    if retrieval.get("rerankFallbackHitCount") != 0:
        _block(blockers, "retrieval_rerank_fallback", "headline retrieval cannot contain fallback-ranked final hits")
    if not retrieval.get("datasetHash") or not _nested(retrieval, "splitHashes", "holdout"):
        _block(blockers, "retrieval_hash_missing", "retrieval dataset and holdout hashes are required")
    if set((retrieval.get("perFormat") or {}).keys()) != EXPECTED_FORMATS:
        _block(blockers, "retrieval_format_scope_mismatch", "retrieval scope must be exactly PDF, SEC_HTML, and XLSX")


def _check_answer(
    retrieval: Mapping[str, Any],
    manifest: Mapping[str, Any],
    rows: Sequence[Mapping[str, Any]],
    failures: Sequence[Mapping[str, Any]],
    blockers: list[dict[str, str]],
) -> None:
    config = manifest.get("config") or {}
    if len(rows) != EXPECTED_HOLDOUT_ROWS:
        _block(blockers, "answer_row_count_mismatch", "answer harness must settle exactly 98 rows")
    if failures:
        _block(blockers, "answer_structured_failures", "answer harness failures.jsonl must be empty")
    if config.get("controlModes") != ["full-rag"] or config.get("splits") != ["holdout"]:
        _block(blockers, "answer_scope_mismatch", "answer run must be full-rag over holdout only")
    if config.get("finalTopK") != 3:
        _block(blockers, "answer_topk_mismatch", "answer run must use finalTopK=3")
    if (_canonical(config.get("llmProvider")), _canonical(config.get("llmModel"))) != ANSWER_ROLE:
        _block(blockers, "answer_role_mismatch", "answer role must be explicit zai/glm-5.1")
    if _uses_automatic_fallback(config):
        _block(blockers, "answer_automatic_fallback", "headline answer execution cannot use automatic fallback")
    if manifest.get("datasetHash") != retrieval.get("datasetHash"):
        _block(blockers, "answer_dataset_hash_mismatch", "answer input must match retrieval export dataset hash")
    if _nested(config, "splitHashes", "holdout") != _nested(retrieval, "splitHashes", "holdout"):
        _block(blockers, "answer_split_hash_mismatch", "answer holdout hash must match retrieval export")
    for field in ("answerPromptVersion", "answerPromptSha256", "citationParserVersion"):
        if not config.get(field):
            _block(blockers, "answer_contract_identity_missing", f"answer manifest is missing {field}")


def _check_ragas(
    answer_manifest: Mapping[str, Any],
    manifest: Mapping[str, Any],
    metrics: Mapping[str, Any],
    rows: Sequence[Mapping[str, Any]],
    failures: Sequence[Mapping[str, Any]],
    blockers: list[dict[str, str]],
) -> None:
    config = manifest.get("config") or {}
    if len(rows) != EXPECTED_HOLDOUT_ROWS:
        _block(blockers, "factual_row_count_mismatch", "RAGAS must emit exactly 98 scored rows")
    if failures:
        _block(blockers, "ragas_structured_failures", "RAGAS failures.jsonl must be empty")
    if config.get("metricNames") != ["factual_correctness"]:
        _block(blockers, "ragas_metric_scope_mismatch", "RAGAS headline run must score factual_correctness only")
    if (_canonical(config.get("judgeProvider")), _canonical(config.get("judgeModel"))) != JUDGE_ROLE:
        _block(blockers, "judge_role_mismatch", "Judge role must be explicit deepseek/deepseek-chat")
    if _uses_automatic_fallback(config):
        _block(blockers, "judge_automatic_fallback", "headline Judge execution cannot use automatic fallback")
    if config.get("inputRunId") != answer_manifest.get("runId"):
        _block(blockers, "ragas_input_run_mismatch", "RAGAS input run must be the headline answer run")
    if config.get("inputConfigFingerprint") != answer_manifest.get("configFingerprint"):
        _block(blockers, "ragas_input_fingerprint_mismatch", "RAGAS input fingerprint must match the answer run")
    completion = _nested(metrics, "completion", "factual_correctness") or {}
    if completion.get("expected") != EXPECTED_HOLDOUT_ROWS or completion.get("numeric") != EXPECTED_HOLDOUT_ROWS:
        _block(blockers, "factual_completion_mismatch", "factual_correctness requires 98/98 numeric scores")
    numeric_rows = sum(
        _number(_nested(row, "metadata", "ragasScores", "factual_correctness")) is not None
        for row in rows
    )
    if numeric_rows != EXPECTED_HOLDOUT_ROWS:
        _block(blockers, "factual_row_scores_incomplete", "every RAGAS row must contain a numeric factual_correctness score")
    if _number(_nested(metrics, "ragas", "factual_correctness")) is None:
        _block(blockers, "factual_metric_missing", "factual_correctness aggregate must be numeric")
    for field in ("ragasVersion", "scorerConfigFingerprint", "scorerConfig"):
        if not config.get(field):
            _block(blockers, "ragas_identity_missing", f"RAGAS manifest is missing {field}")


def _check_ingestion(ingestion: Mapping[str, Any], blockers: list[dict[str, str]]) -> None:
    model = ingestion.get("model") or {}
    if (_canonical(model.get("provider")), _canonical(model.get("id"))) != INGESTION_ROLE:
        _block(blockers, "ingestion_role_mismatch", "ingestion role must be explicit zai/glm-5.1")
    if model.get("clientKey") != INGESTION_CLIENT_KEY:
        _block(
            blockers,
            "ingestion_client_key_mismatch",
            "ingestion client key must be glm-5.1",
        )
    for field in (
        "gitBranch",
        "gitSha",
        "workingTreeContentSha256",
        "sourceManifestHash",
        "runStartedAt",
        "artifactWriteTime",
    ):
        if not ingestion.get(field):
            _block(blockers, "ingestion_provenance_missing", f"ingestion provenance is missing {field}")
    if not ingestion.get("documentPromptVersion") or not ingestion.get("contextPromptVersion"):
        _block(blockers, "ingestion_prompt_identity_missing", "both ingestion prompt versions are required")
    if ingestion.get("sourceCount") != EXPECTED_SOURCE_COUNT:
        _block(blockers, "ingestion_source_count_mismatch", "targeted ingestion provenance must cover 115 sources")
    if ingestion.get("completedSources") != EXPECTED_SOURCE_COUNT:
        _block(blockers, "ingestion_source_completion_mismatch", "all 115 sources must complete")
    if ingestion.get("failedSources") != 0:
        _block(blockers, "ingestion_source_failures", "accepted ingestion provenance cannot contain source failures")
    persisted = ingestion.get("persistedChildren")
    complete_counts = (
        ingestion.get("childrenWithDocumentContext"),
        ingestion.get("childrenWithContextPrefix"),
        ingestion.get("childrenWithMatchingProvenance"),
    )
    if not isinstance(persisted, int) or persisted <= 0 or any(value != persisted for value in complete_counts):
        _block(
            blockers,
            "ingestion_child_provenance_incomplete",
            "every persisted current-revision Child must carry document/context text and matching GLM prompt provenance",
        )
    elapsed = _number(ingestion.get("runWallClockElapsedMs"))
    if elapsed is None or elapsed < 0:
        _block(blockers, "ingestion_elapsed_missing", "runWallClockElapsedMs must be a non-negative number")
    if ingestion.get("normalRuntimeAssignmentChanged") is not False:
        _block(blockers, "normal_runtime_assignment_changed", "accepted eval cannot change normal-runtime model assignment")
    if _uses_automatic_fallback(ingestion):
        _block(blockers, "ingestion_automatic_fallback", "accepted ingestion cannot use automatic fallback")


def _metric_identities(
    *,
    retrieval: Mapping[str, Any],
    question_manifest: Mapping[str, Any],
    answer_manifest: Mapping[str, Any],
    ragas_manifest: Mapping[str, Any],
    ingestion: Mapping[str, Any],
) -> dict[str, Any]:
    answer_config = answer_manifest.get("config") or {}
    ragas_config = ragas_manifest.get("config") or {}
    question = {
        "baseHash": question_manifest.get("baseHash"),
        "splitHashes": _question_split_hashes(question_manifest),
    }
    answer = {
        "provider": _canonical(answer_config.get("llmProvider")),
        "model": _canonical(answer_config.get("llmModel")),
        "promptVersion": answer_config.get("answerPromptVersion"),
        "promptSha256": answer_config.get("answerPromptSha256"),
    }
    retrieval_identity = {
        "definition": RETRIEVAL_METRIC_DEFINITION,
        "question": question,
        "corpusSourceManifestHash": ingestion.get("sourceManifestHash"),
        "topK": retrieval.get("topK"),
        "candidateK": retrieval.get("candidateK"),
        "rrfK": retrieval.get("rrfK"),
        "retrievalConfig": retrieval.get("retrievalConfig"),
    }
    return {
        "rawChildRecallAt3": retrieval_identity,
        "ragasFactualCorrectness": {
            "retrieval": retrieval_identity,
            "answer": answer,
            "judgeProvider": _canonical(ragas_config.get("judgeProvider")),
            "judgeModel": _canonical(ragas_config.get("judgeModel")),
            "judgeTemperature": ragas_config.get("judgeTemperature"),
            "ragasVersion": ragas_config.get("ragasVersion"),
            "scorerConfigFingerprint": ragas_config.get("scorerConfigFingerprint"),
        },
        "oracleCitationHitRate": {
            "definition": CITATION_METRIC_DEFINITION,
            "retrieval": retrieval_identity,
            "answer": answer,
            "citationParserVersion": answer_config.get("citationParserVersion"),
        },
    }


def _baseline_comparisons(
    headlines: Mapping[str, Any],
    identities: Mapping[str, Any],
    baseline: Mapping[str, Any] | None,
) -> dict[str, Any]:
    comparisons: dict[str, Any] = {}
    baseline_values = baseline.get("headlineMetrics") or {} if baseline else {}
    baseline_identities = baseline.get("metricIdentities") or {} if baseline else {}
    for metric_name, value in headlines.items():
        if baseline is None:
            comparisons[metric_name] = {"comparable": False, "reason": "baseline_not_provided", "delta": None}
        elif identities.get(metric_name) != baseline_identities.get(metric_name):
            comparisons[metric_name] = {"comparable": False, "reason": "identity_mismatch", "delta": None}
        elif _number(baseline_values.get(metric_name)) is None:
            comparisons[metric_name] = {"comparable": False, "reason": "baseline_value_missing", "delta": None}
        else:
            comparisons[metric_name] = {
                "comparable": True,
                "reason": None,
                "delta": float(value) - float(baseline_values[metric_name]),
            }
    return comparisons


def _render_markdown(report: Mapping[str, Any]) -> str:
    lines = ["# PHASE-05 RAG headline evaluation", "", f"Status: **{report['status'].upper()}**", ""]
    headlines = report.get("headlineMetrics") or {}
    if headlines:
        lines.extend([
            "## Headline quality metrics",
            "",
            f"- Raw-Child Recall@3 (300 targeted questions): {headlines['rawChildRecallAt3']:.4f}",
            f"- RAGAS Factual Correctness (98 targeted holdout): {headlines['ragasFactualCorrectness']:.4f}",
            f"- Oracle Citation Hit Rate (98 targeted holdout): {headlines['oracleCitationHitRate']:.4f}",
            "",
        ])
    else:
        lines.extend(["Headline metrics were suppressed because publication gates did not pass.", ""])
    blockers = report.get("blockers") or []
    if blockers:
        lines.extend(["## Blocking diagnostics", ""])
        lines.extend(f"- `{item['code']}`: {item['detail']}" for item in blockers)
        lines.append("")
    return "\n".join(lines)


def _question_split_hashes(question: Mapping[str, Any]) -> dict[str, Any]:
    return {
        "calibration": question.get("calibrationHash"),
        "development": question.get("developmentHash"),
        "holdout": question.get("holdoutHash"),
    }


def _block(blockers: list[dict[str, str]], code: str, detail: str) -> None:
    blockers.append({"code": code, "detail": detail})


def _canonical(value: Any) -> str:
    return str(value or "").strip().lower()


def _number(value: Any) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    return float(value)


def _uses_automatic_fallback(config: Mapping[str, Any]) -> bool:
    return any(
        config.get(field) not in (None, False, "", 0)
        for field in ("fallbackUsed", "autoFallback", "providerFallbackUsed", "modelFallbackUsed")
    )


def _nested(value: Mapping[str, Any], *path: str) -> Any:
    current: Any = value
    for name in path:
        if not isinstance(current, Mapping):
            return None
        current = current.get(name)
    return current


def _read_json(path: Path | None) -> dict[str, Any]:
    if path is None:
        return {}
    value = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(value, dict):
        raise ValueError(f"expected JSON object: {path}")
    return value


def _read_jsonl(path: Path) -> list[dict[str, Any]]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
