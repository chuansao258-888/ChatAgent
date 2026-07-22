"""Focused regression for the BGE reranker model input authority (RAG-RR-AC-003).

The installed FlagEmbedding ``FlagReranker`` constructor accepts ``max_length`` as the
total query+passage+special-tokens pair bound and ``query_max_length`` as the query cap.
The misleading ``passage_max_length`` keyword is removed. This test proves the registry
constructs the reranker with ``max_length=8192`` and ``query_max_length=256`` and that
``/ready`` (or ``/health``) reports the same effective ``max_length``.
"""

from __future__ import annotations

import importlib
import os
import sys
import unittest
from unittest import mock


class RerankerServerMaxLengthTest(unittest.TestCase):
    def _load_module(self, captured_kwargs: dict[str, object]) -> object:
        fake_reranker = mock.MagicMock(name="FlagReranker")
        flag_embedding_module = mock.MagicMock(name="FlagEmbedding")
        flag_embedding_module.FlagReranker = mock.MagicMock(side_effect=lambda *args, **kwargs: (
            captured_kwargs.update(kwargs), fake_reranker)[1])

        # torch and psutil are heavy optional deps the server imports at module load; mock
        # them so re-import across test methods stays side-effect free.
        fake_torch = mock.MagicMock(name="torch")
        fake_psutil = mock.MagicMock(name="psutil")

        modules_to_drop = [
            name for name in list(sys.modules)
            if name == "rerank_server"
            or name.startswith("FlagEmbedding")
            or name == "torch"
            or name == "psutil"
        ]
        for name in modules_to_drop:
            del sys.modules[name]

        with mock.patch.dict(sys.modules, {
            "FlagEmbedding": flag_embedding_module,
            "torch": fake_torch,
            "psutil": fake_psutil,
        }):
            module = importlib.import_module("rerank_server")
        return module

    def test_registry_constructs_flag_reranker_with_real_total_max_length(self) -> None:
        captured: dict[str, object] = {}
        module = self._load_module(captured)

        module.registry.get("BAAI/bge-reranker-v2-m3")

        self.assertIn("max_length", captured)
        self.assertEqual(captured["max_length"], 8192)
        self.assertEqual(captured.get("query_max_length"), 256)
        self.assertNotIn("passage_max_length", captured)

    def test_status_reports_effective_max_length_matching_authority(self) -> None:
        captured: dict[str, object] = {}
        module = self._load_module(captured)

        snapshot = module.service_status.snapshot()
        self.assertEqual(snapshot.get("max_length"), module.DEFAULT_MAX_LENGTH)
        self.assertEqual(snapshot.get("max_length"), 8192)
        self.assertEqual(snapshot.get("query_max_length"), module.DEFAULT_QUERY_MAX_LENGTH)
        self.assertNotIn("passage_max_length", snapshot)

    def test_module_exposes_single_max_length_authority_constant(self) -> None:
        captured: dict[str, object] = {}
        module = self._load_module(captured)

        self.assertTrue(hasattr(module, "DEFAULT_MAX_LENGTH"))
        self.assertEqual(module.DEFAULT_MAX_LENGTH, 8192)
        self.assertFalse(hasattr(module, "DEFAULT_PASSAGE_MAX_LENGTH"))


if __name__ == "__main__":
    unittest.main()
