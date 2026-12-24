"""智能问答应明确区分公开演示限制和独立环境的模型配置问题。"""

import json
from unittest import IsolatedAsyncioTestCase
from unittest.mock import patch

from app.config import settings
from app.errors import ERR_EMBEDDING_NOT_CONFIGURED, ERR_LLM_NOT_CONFIGURED, ERR_SANDBOX_RESTRICTED
from app.routers.chat import rag_ask
from app.schemas import RagAskRequest


class RagAskTests(IsolatedAsyncioTestCase):
    async def test_preflight_errors_stop_before_retrieval_and_generation(self):
        cfg = {"endpoint": "https://example.invalid/v1", "model": "sample", "key": "test-only"}
        cases = [
            (True, cfg, cfg, ERR_SANDBOX_RESTRICTED, "公开演示环境"),
            (False, None, None, ERR_LLM_NOT_CONFIGURED, "对话模型"),
            (False, cfg, None, ERR_EMBEDDING_NOT_CONFIGURED, "向量模型"),
        ]
        for sandbox, chat_cfg, embed_cfg, code, reason in cases:
            with self.subTest(code=code), \
                 patch.multiple(settings, sqw_public_sandbox=sandbox, sqw_qa_token="", llm_api_key="", embedding_api_key=""), \
                 patch("app.routers.chat.embed_texts") as embed, \
                 patch("app.routers.chat.vector_store.search") as search, \
                 patch("app.routers.chat.stream_chat_events") as generate:
                response = await rag_ask(RagAskRequest(
                    question="山东今年光伏发电量日期排名情况",
                    model_config=chat_cfg,
                    embedding_config=embed_cfg,
                ))
                events = [item async for item in response.body_iterator]
                self.assertEqual([item["event"] for item in events], ["start", "error"])
                error = json.loads(events[-1]["data"])
                self.assertEqual(error["code"], code)
                self.assertIn(reason, error["message"])
                embed.assert_not_called()
                search.assert_not_called()
                generate.assert_not_called()
