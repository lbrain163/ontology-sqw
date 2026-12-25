"""Offline checks. No provider credentials or network access."""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import relay


class RelayTests(unittest.TestCase):
    def test_fixed_models_and_plain_text_only(self):
        request = {"question": "举例", "snippets": ["演示记录"]}
        payload = relay.model_input("/answer", request)
        self.assertEqual(payload["model"], "DeepSeek-Flash")
        self.assertTrue(payload["stream"])
        self.assertEqual(payload["messages"][0]["role"], "system")
        self.assertIn("[1] 演示记录", payload["messages"][-1]["content"])
        for extra in ({"model": "other"}, {"tools": []}, {"endpoint": "http://example.invalid"},
                      {"history": [{"role": "system", "content": "test"}]}, {"question": "x"*1001}):
            with self.assertRaises(ValueError):
                relay.model_input("/answer", {**request, **extra})
        for batch in ([], ["x"]*11, [" "], [None]):
            with self.assertRaises(ValueError):
                relay.model_input("/embed", {"texts": batch})

    def test_embedding_order_and_shape(self):
        def row(i):
            return {"index": i, "embedding": [i+1.0]*1024}
        data = {"model": "BAAI/bge-m3", "data": [row(1), row(0)]}
        self.assertEqual(relay.vectors(data, 2)[0][0], 1)
        for bad in (row(0), {"index": 1, "embedding": [1.0]},
                    {"index": 1, "embedding": [float("nan")]*1024}):
            with self.assertRaises(ValueError):
                relay.vectors({**data, "data": [bad, row(0)]}, 2)

    def test_chat_fixed_destination_and_shared_budget(self):
        data = {"purpose": "agent", "instruction": "业务角色", "question": "如何计算收益？", "history": []}
        self.assertEqual(relay.ROUTES["/chat"], relay.ROUTES["/answer"])
        for purpose in ("agent", "workflow", "chat", "alarm"):
            req = relay.model_input("/chat", {**data, "purpose": purpose})
            self.assertEqual(req["model"], "DeepSeek-Flash")
            self.assertEqual(req["messages"][0], {"role": "system", "content": relay.CHAT_SYSTEM})
            self.assertIn(data["instruction"], req["messages"][-1]["content"])
            self.assertNotIn("tools", req)
        for extra in ({"model": "other"}, {"endpoint": "other"}, {"tools": []}, {"purpose": "custom"},
                      {"history": [{"role": "system", "content": "x"}]}, {"question": "x"*14001}):
            with self.assertRaises(ValueError):
                relay.model_input("/chat", {**data, **extra})
        with tempfile.TemporaryDirectory() as tmp, patch.object(relay, "LIMITS", {"/answer": (1, 2)}):
            db = Path(tmp) / "usage.db"
            self.assertTrue(relay.reserve("/chat", db))
            self.assertFalse(relay.reserve("/answer", db))

    def test_stream_requires_a_complete_answer(self):
        delta = b'data: {"choices":[{"delta":{"content":"ok","reasoning_content":"hidden"}}]}'
        stop = b'data: {"choices":[{"finish_reason":"stop"}]}'
        end = b'data: [DONE]'
        self.assertEqual(list(relay.answer_lines([delta, stop, end])), [{"content":"ok"}, {"done":True}])
        for partial in ([stop, end], [delta, end], [delta, stop], [delta, stop.replace(b"stop", b"length"), end]):
            with self.assertRaises(ValueError):
                list(relay.answer_lines(partial))

    def test_rolling_budget_is_persistent_and_separate(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(relay, "LIMITS", {"/answer": (1, 2), "/embed": (1, 1)}):
            db = Path(tmp) / "usage.db"
            with patch("relay.time.time", return_value=100000):
                self.assertTrue(relay.reserve("/answer", db))
                self.assertFalse(relay.reserve("/answer", db))
                self.assertTrue(relay.reserve("/embed", db))
            with patch("relay.time.time", return_value=100070):
                self.assertTrue(relay.reserve("/answer", db))
                self.assertFalse(relay.reserve("/embed", db))
            with patch("relay.time.time", return_value=100140):
                self.assertFalse(relay.reserve("/answer", db))


if __name__ == "__main__":
    unittest.main()
