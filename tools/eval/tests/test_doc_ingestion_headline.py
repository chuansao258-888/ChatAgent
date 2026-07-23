from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from chatagent_eval.doc_ingestion_headline import write_doc_ingestion_headline_report


class DocIngestionHeadlineTest(unittest.TestCase):
    def test_publishes_exactly_three_metrics_only_after_complete_settlement(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-pass")
            report = _json(run_dir / "report.json")
            self.assertEqual("pass", report["status"])
            self.assertEqual(
                {"rawChildRecallAt3", "ragasFactualCorrectness", "oracleCitationHitRate"},
                set(report["headlineMetrics"]),
            )
            self.assertEqual(1.0, report["headlineMetrics"]["oracleCitationHitRate"])
            self.assertEqual(report["modelRoles"]["ingestion"], report["modelRoles"]["answer"])
            self.assertNotEqual(report["modelRoles"]["answer"], report["modelRoles"]["judge"])
            self.assertIn("Raw-Child Recall@3", (run_dir / "report.md").read_text(encoding="utf-8"))

    def test_suppresses_headlines_for_partial_or_null_factual_scores(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            ragas_rows = _jsonl(paths["ragas_artifact"] / "samples.jsonl")[:-1]
            _write_jsonl(paths["ragas_artifact"] / "samples.jsonl", ragas_rows)
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-partial")
            report = _json(run_dir / "report.json")
            self.assertEqual("fail", report["status"])
            self.assertEqual({}, report["headlineMetrics"])
            self.assertIn("factual_row_count_mismatch", {item["code"] for item in report["blockers"]})

    def test_suppresses_headlines_for_invalid_citation_marker(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            answer_rows = _jsonl(paths["answer_artifact"] / "samples.jsonl")
            answer_rows[0]["metadata"]["citations"][0].update({
                "valid": False,
                "supported": False,
                "sourceLocator": None,
                "invalidReason": "missing_source_locator",
            })
            _write_jsonl(paths["answer_artifact"] / "samples.jsonl", answer_rows)
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-invalid-citation")
            report = _json(run_dir / "report.json")
            self.assertEqual({}, report["headlineMetrics"])
            self.assertEqual(1, report["diagnostics"]["citation"]["invalidCitationCount"])

    def test_suppresses_delta_when_metric_identity_differs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            first = write_doc_ingestion_headline_report(**paths, run_id="headline-baseline")
            baseline = _json(first / "report.json")
            baseline["metricIdentities"]["rawChildRecallAt3"]["topK"] = 8
            baseline_path = Path(tmp) / "baseline.json"
            _write_json(baseline_path, baseline)
            current = write_doc_ingestion_headline_report(
                **paths,
                run_id="headline-current",
                baseline_report_path=baseline_path,
            )
            comparison = _json(current / "report.json")["baselineComparisons"]["rawChildRecallAt3"]
            self.assertFalse(comparison["comparable"])
            self.assertIsNone(comparison["delta"])
            self.assertEqual("identity_mismatch", comparison["reason"])

    def test_suppresses_headlines_when_retrieval_used_rerank_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            retrieval = _json(paths["retrieval_metrics_path"])
            retrieval["fullyRerankedQueryCount"] = 299
            retrieval["rerankFallbackHitCount"] = 1
            _write_json(paths["retrieval_metrics_path"], retrieval)
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-rerank-fallback")
            report = _json(run_dir / "report.json")
            self.assertEqual({}, report["headlineMetrics"])
            self.assertIn("retrieval_rerank_fallback", {item["code"] for item in report["blockers"]})

    def test_rejects_answer_judge_identity_collision(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            manifest_path = paths["answer_artifact"] / "manifest.json"
            manifest = _json(manifest_path)
            manifest["config"]["llmProvider"] = "deepseek"
            manifest["config"]["llmModel"] = "deepseek-chat"
            _write_json(manifest_path, manifest)
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-self-judge")
            blockers = {item["code"] for item in _json(run_dir / "report.json")["blockers"]}
            self.assertIn("answer_judge_role_collision", blockers)

    def test_rejects_missing_or_wrong_glm_ingestion_provenance(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            provenance = _json(paths["ingestion_provenance_path"])
            provenance["model"]["id"] = "another-model"
            provenance["model"].pop("clientKey")
            provenance.pop("documentPromptVersion")
            _write_json(paths["ingestion_provenance_path"], provenance)
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-wrong-ingestion")
            blockers = {item["code"] for item in _json(run_dir / "report.json")["blockers"]}
            self.assertIn("ingestion_role_mismatch", blockers)
            self.assertIn("ingestion_client_key_mismatch", blockers)
            self.assertIn("ingestion_prompt_identity_missing", blockers)

    def test_rejects_wrong_zai_model_identity(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            provenance = _json(paths["ingestion_provenance_path"])
            provenance["model"]["id"] = "glm-4.7"
            _write_json(paths["ingestion_provenance_path"], provenance)
            answer_manifest_path = paths["answer_artifact"] / "manifest.json"
            answer_manifest = _json(answer_manifest_path)
            answer_manifest["config"]["llmModel"] = "glm-4.7"
            _write_json(answer_manifest_path, answer_manifest)

            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-wrong-zai-model")
            blockers = {item["code"] for item in _json(run_dir / "report.json")["blockers"]}
            self.assertIn("ingestion_role_mismatch", blockers)
            self.assertIn("answer_role_mismatch", blockers)

    def test_rejects_nonzero_source_failures(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            provenance = _json(paths["ingestion_provenance_path"])
            provenance["completedSources"] = 114
            provenance["failedSources"] = 1
            _write_json(paths["ingestion_provenance_path"], provenance)
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-source-failure")
            blockers = {item["code"] for item in _json(run_dir / "report.json")["blockers"]}
            self.assertIn("ingestion_source_completion_mismatch", blockers)
            self.assertIn("ingestion_source_failures", blockers)

    def test_rejects_incomplete_child_provenance(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            provenance = _json(paths["ingestion_provenance_path"])
            provenance["childrenWithMatchingProvenance"] -= 1
            _write_json(paths["ingestion_provenance_path"], provenance)
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-child-provenance")
            blockers = {item["code"] for item in _json(run_dir / "report.json")["blockers"]}
            self.assertIn("ingestion_child_provenance_incomplete", blockers)

    def test_rejects_automatic_role_fallback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            paths = _complete_artifacts(Path(tmp))
            manifest_path = paths["answer_artifact"] / "manifest.json"
            manifest = _json(manifest_path)
            manifest["config"]["fallbackUsed"] = True
            _write_json(manifest_path, manifest)
            run_dir = write_doc_ingestion_headline_report(**paths, run_id="headline-fallback")
            blockers = {item["code"] for item in _json(run_dir / "report.json")["blockers"]}
            self.assertIn("answer_automatic_fallback", blockers)


def _complete_artifacts(root: Path) -> dict:
    answer = root / "answer"
    ragas = root / "ragas"
    output = root / "out"
    answer.mkdir()
    ragas.mkdir()
    output.mkdir()

    retrieval_path = root / "retrieval-metrics.json"
    question_path = root / "questions.manifest.json"
    ingestion_path = root / "ingestion-model-provenance.json"
    retrieval = {
        "runId": "accepted-retrieval",
        "acceptedSize": True,
        "datasetHash": "sha256:retrieval",
        "splitHashes": {"holdout": "sha256:holdout-export"},
        "queryCount": 300,
        "fullyRerankedQueryCount": 300,
        "rerankFallbackHitCount": 0,
        "contextRecallAt3": 0.82,
        "topK": 3,
        "candidateK": 12,
        "rrfK": 60,
        "retrievalConfig": {
            "topK": 3,
            "candidateK": 12,
            "rrfK": 60,
            "embeddingProvider": "ollama",
            "embeddingModel": "bge-m3",
            "rerankerProvider": "bge",
            "rerankerModel": "bge-reranker-v2-m3",
        },
        "perFormat": {"PDF": {}, "SEC_HTML": {}, "XLSX": {}},
    }
    question = {
        "baseHash": "sha256:questions",
        "calibrationHash": "sha256:calibration",
        "developmentHash": "sha256:development",
        "holdoutHash": "sha256:holdout",
        "totalQuestions": 300,
        "perSplitCounts": {"calibration": 162, "development": 40, "holdout": 98},
        "perFormatCounts": {"PDF": 100, "SEC_HTML": 100, "XLSX": 100},
    }
    answer_config = {
        "controlModes": ["full-rag"],
        "splits": ["holdout"],
        "finalTopK": 3,
        "llmProvider": "zai",
        "llmModel": "glm-5.1",
        "splitHashes": {"holdout": "sha256:holdout-export"},
        "answerPromptVersion": "citation-v1",
        "answerPromptSha256": "a" * 64,
        "citationParserVersion": "numeric-v1",
    }
    answer_manifest = {
        "runId": "answer-run",
        "datasetHash": "sha256:retrieval",
        "configFingerprint": "answer-fingerprint",
        "config": answer_config,
    }
    answer_rows = [
        {
            "sampleId": f"sample-{index}-full-rag",
            "referenceContextIds": [f"child-{index}"],
            "metadata": {
                "controlRun": {"mode": "full-rag"},
                "citations": [{
                    "marker": "[1]",
                    "contextIndex": 1,
                    "sourceChunkId": f"child-{index}",
                    "sourceLocator": f"Page {index + 1}",
                    "valid": True,
                    "supported": True,
                }],
            },
        }
        for index in range(98)
    ]
    ragas_manifest = {
        "runId": "ragas-run",
        "config": {
            "metricNames": ["factual_correctness"],
            "judgeProvider": "deepseek",
            "judgeModel": "deepseek-chat",
            "judgeTemperature": 0.0,
            "inputRunId": "answer-run",
            "inputConfigFingerprint": "answer-fingerprint",
            "ragasVersion": "0.4.3",
            "scorerConfig": {"factualCorrectnessMode": "f1"},
            "scorerConfigFingerprint": "b" * 64,
        },
    }
    ragas_metrics = {
        "ragas": {"factual_correctness": 0.76},
        "completion": {"factual_correctness": {"expected": 98, "numeric": 98}},
    }
    ragas_rows = [
        {"sampleId": f"sample-{index}-full-rag", "metadata": {"ragasScores": {"factual_correctness": 0.76}}}
        for index in range(98)
    ]
    ingestion = {
        "model": {
            "provider": "zai",
            "id": "glm-5.1",
            "clientKey": "glm-5.1",
        },
        "gitBranch": "feat/rag-ingestion-parent-child-refactor",
        "gitSha": "abc123",
        "workingTreeContentSha256": "sha256:" + "e" * 64,
        "sourceManifestHash": "sha256:" + "d" * 64,
        "sourceCount": 115,
        "documentPromptVersion": "v2",
        "contextPromptVersion": "v2",
        "completedSources": 115,
        "failedSources": 0,
        "persistedChildren": 1000,
        "childrenWithDocumentContext": 1000,
        "childrenWithContextPrefix": 1000,
        "childrenWithMatchingProvenance": 1000,
        "runStartedAt": "2026-07-21T08:00:00",
        "artifactWriteTime": "2026-07-21T08:30:00",
        "runWallClockElapsedMs": 1_800_000,
        "normalRuntimeAssignmentChanged": False,
    }
    _write_json(retrieval_path, retrieval)
    _write_json(question_path, question)
    _write_json(ingestion_path, ingestion)
    _write_json(answer / "manifest.json", answer_manifest)
    _write_jsonl(answer / "samples.jsonl", answer_rows)
    _write_jsonl(answer / "failures.jsonl", [])
    _write_json(ragas / "manifest.json", ragas_manifest)
    _write_json(ragas / "metrics.json", ragas_metrics)
    _write_jsonl(ragas / "samples.jsonl", ragas_rows)
    _write_jsonl(ragas / "failures.jsonl", [])
    return {
        "retrieval_metrics_path": retrieval_path,
        "question_manifest_path": question_path,
        "answer_artifact": answer,
        "ragas_artifact": ragas,
        "ingestion_provenance_path": ingestion_path,
        "output_root": output,
    }


def _json(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def _jsonl(path: Path) -> list[dict]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line]


def _write_json(path: Path, value: dict) -> None:
    path.write_text(json.dumps(value), encoding="utf-8")


def _write_jsonl(path: Path, rows: list[dict]) -> None:
    path.write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")


if __name__ == "__main__":
    unittest.main()
