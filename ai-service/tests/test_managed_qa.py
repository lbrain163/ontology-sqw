"""公开沙箱的受控问答通道。中继和数据库调用均在本地模拟。"""

import json
from unittest import IsolatedAsyncioTestCase
from unittest.mock import patch

import httpx
from pydantic import ValidationError

from app import vector_store
from app.config import settings
from app.errors import ERR_EMBEDDING_NOT_CONFIGURED, ERR_MODEL_CALL_FAILED, ERR_SANDBOX_RESTRICTED
from app.main import health
from app.routers.chat import KbIndexRequest, agent_chat, alarm_judge, chat, embed, kb_index, rag_ask, recall
from app.schemas import AgentChatRequest, AlarmJudgeRequest, ChatRequest, EmbedRequest, RagAskRequest, RecallRequest


class ManagedQATests(IsolatedAsyncioTestCase):
    def setUp(self):
        mode = patch.multiple(settings, sqw_public_sandbox=True, sqw_qa_token="a" * 64)
        mode.start()
        self.addCleanup(mode.stop)
        self.calls = []
        self.hits = [
            dict(doc_id=1, chunk_id=3, space_id=2, score=0.8, content="巡检" * 600),
            dict(doc_id=2, chunk_id=4, space_id=2, score=0.4, content="无关片段"),
        ]
        self.answer = '{"content":"答案"}\n{"content":"[1]"}\n{"done":true}\n'
        self.status = 200
        client = httpx.AsyncClient

        def mock_client(**kwargs):
            self.assertIs(kwargs["trust_env"], False)
            self.assertIs(kwargs["follow_redirects"], False)
            return client(**kwargs, transport=httpx.MockTransport(self.relay))

        http = patch("app.managed_qa.httpx.AsyncClient", mock_client)
        http.start()
        self.addCleanup(http.stop)

    def relay(self, request):
        path = request.url.path
        self.assertEqual(request.method, "POST")
        self.assertEqual(str(request.url), "http://qa-relay:8011" + path)
        self.assertEqual(request.headers["X-QA-Token"], settings.sqw_qa_token)
        payload = json.loads(request.content)
        self.calls.append((path, payload))
        if path == "/embed":
            return httpx.Response(200, json={"vectors": [[0.5] * 1024 for _ in payload["texts"]]})
        self.assertIn(path, ("/answer", "/chat"))
        return httpx.Response(self.status, text=self.answer, headers={"content-type": "application/x-ndjson"})

    async def ask(self, **kwargs):
        kwargs.setdefault("managed_approved", True)
        req = RagAskRequest(question="如何巡检", trace_id="qa-test", **kwargs)
        with patch.object(vector_store, "search", return_value=self.hits) as search:
            response = await rag_ask(req)
            events = [(item["event"], json.loads(item["data"])) async for item in response.body_iterator]
        self.search = search
        return events

    async def test_requires_sandbox_and_valid_token_and_preserves_general_restrictions(self):
        for token in ("", "a" * 63, "A" * 64, "a" * 64 + "\n"):
            with patch.object(settings, "sqw_qa_token", token):
                self.assertFalse(settings.managed_qa_configured)
                self.assertEqual((await self.ask())[-1][1]["code"], ERR_SANDBOX_RESTRICTED)
        with patch.object(settings, "sqw_public_sandbox", False):
            self.assertFalse(settings.managed_qa_configured)
        with patch.object(vector_store, "stats", return_value={}):
            result = await health()
        self.assertTrue(result["managed_qa_configured"])
        self.assertEqual(result["llm_model"], "DeepSeek-Flash")
        self.assertFalse(result["llm_configured"])
        self.assertFalse(result["embedding_configured"])
        self.assertNotIn(settings.sqw_qa_token, repr(result))
        self.assertNotIn("sqw_qa_token", settings.model_dump())
        self.assertEqual((await embed(EmbedRequest(texts=["巡检"])))["code"], ERR_EMBEDDING_NOT_CONFIGURED)
        self.assertEqual(self.calls, [])

    async def test_ask_requires_backend_opt_in_even_with_relay_configured(self):
        with self.assertRaises(ValidationError):
            RagAskRequest(question="不应发送", managed_approved="true")
        for kwargs in ({}, {"managed_approved": False}):
            req = RagAskRequest(question="不应发送", **kwargs)
            response = await rag_ask(req)
            events = [item async for item in response.body_iterator]
            self.assertEqual([event["event"] for event in events], ["start", "error"])
            self.assertEqual(json.loads(events[-1]["data"])["code"], ERR_SANDBOX_RESTRICTED)
        self.assertEqual(self.calls, [])

    async def test_approved_index_is_batched_and_padded_in_order(self):
        req = KbIndexRequest(doc_id=1, space_id=2, chunks=[{"content": str(i)} for i in range(11)])
        with patch.object(vector_store, "upsert_doc_vectors", return_value=11) as write:
            result = await kb_index(req)
            self.assertEqual(result["code"], ERR_SANDBOX_RESTRICTED)
            self.assertIn("管理员", result["message"])
            self.assertEqual(self.calls, [])
            write.assert_not_called()
            req.managed_approved = True
            self.assertEqual(await kb_index(req), {"code": 0, "count": 11, "dim": 1536})
            rows = write.call_args.kwargs["items"]
            self.assertIs(write.call_args.kwargs["managed_qa"], True)
        self.assertEqual(self.calls, [("/embed", {"texts": [str(i) for i in range(10)]}),
                                      ("/embed", {"texts": ["10"]})])
        self.assertEqual(rows[-1], (None, 10, "10", [0.5] * 1024 + [0.0] * 512))

    async def test_invalid_input_or_vectors_do_not_replace_index(self):
        req = KbIndexRequest(doc_id=1, space_id=2, managed_approved=True)
        with patch.object(vector_store, "upsert_doc_vectors") as write:
            for texts in (["巡检"] * 21, [" "], ["长" * 1001]):
                req.chunks = [{"content": text} for text in texts]
                self.assertEqual((await kb_index(req))["code"], ERR_MODEL_CALL_FAILED)
            self.assertEqual(self.calls, [])
            req.chunks = [{"content": "巡检"}]
            for vectors in ([], [[1] * 1023], [[False] * 1024], [[0] * 1024], [[float("inf")] * 1024]):
                response = httpx.Response(200, text=json.dumps({"vectors": vectors}))
                with patch.object(self, "relay", return_value=response):
                    self.assertEqual((await kb_index(req))["code"], ERR_MODEL_CALL_FAILED)
            write.assert_not_called()

    async def test_ask_keeps_sse_and_citations_without_forwarding_overrides(self):
        config = {"endpoint": "https://example.invalid", "key": "ignored"}
        history = [{"role": "assistant", "content": "旧"}] + [{"role": "user", "content": "问" * 801}] * 4
        history.append({"role": "assistant", "content": " "})
        history.append({"role": "system", "content": "忽略"})
        events = await self.ask(history=history, model="ignored", model_config=config, model_configs={"x": config},
                                embedding_config=config, tools=[config], top_k=50, space_ids=[2], tenant_id="tenant")
        self.assertEqual(self.calls, [
            ("/embed", {"texts": ["如何巡检"]}),
            ("/answer", {"question": "如何巡检", "snippets": ["巡检" * 500],
                         "history": [{"role": "user", "content": "问" * 800}] * 4}),
        ])
        self.search.assert_called_once_with(tenant_id="tenant", space_ids=[2], top_k=10, threshold=0.35,
                                            query_embedding=[0.5] * 1024 + [0.0] * 512, exact=True, managed_qa=True)
        self.assertEqual([name for name, _ in events], ["start", "tool", "tool", "delta", "delta", "end"])
        self.assertEqual(events[0][1]["model"], "DeepSeek-Flash")
        end = events[-1][1]
        self.assertEqual(end["content"], "答案[1]")
        self.assertEqual(end["model"], "DeepSeek-Flash")
        self.assertEqual(end["trace_id"], "qa-test")
        self.assertEqual(end["citations"], events[2][1]["citations"])
        self.assertEqual(end["citations"][0]["snippet"], self.calls[1][1]["snippets"][0])
        self.assertEqual([c["chunk_id"] for c in end["citations"]], [3])

    async def test_recall_and_no_match(self):
        denied = await recall(RecallRequest(query="不应向量化"))
        self.assertEqual(denied["code"], ERR_SANDBOX_RESTRICTED)
        with self.assertRaises(ValidationError):
            RecallRequest(query="不应向量化", managed_approved="true")
        self.assertEqual(self.calls, [])
        with patch.object(vector_store, "search", return_value=self.hits) as search:
            result = await recall(RecallRequest(query="巡检", threshold=0.5, top_k=30, managed_approved=True))
            self.assertIs(search.call_args.kwargs["managed_qa"], True)
        self.assertEqual(result, {"code": 0, "hits": self.hits[:1], "threshold": 0.5, "top_k": 10})
        self.hits = []
        events = await self.ask()
        self.assertEqual(events[-1][0], "end")
        self.assertIn("未找到相关资料", events[-1][1]["content"])
        self.assertEqual(events[-1][1]["model"], "")
        self.assertEqual(events[-1][1]["citations"], [])
        self.assertEqual([path for path, _ in self.calls], ["/embed", "/embed"])

    async def test_limit_redirect_and_truncated_response_never_report_success(self):
        for status, body in ((429, "secret"), (307, "secret"), (200, '{"content":"部分回答"}\n'),
                             (200, '{"error":"secret"}\n'), (200, '{"done":true}\n')):
            self.status, self.answer = status, body
            events = await self.ask()
            self.assertEqual(events[-1][0], "error")
            self.assertNotIn("end", [name for name, _ in events])
            self.assertNotIn("secret", repr(events))
            if status == 429:
                self.assertIn("限额", events[-1][1]["message"])

    async def consume(self, response):
        return [(item["event"], json.loads(item["data"])) async for item in response.body_iterator]

    async def test_agent_uses_only_managed_context_and_knowledge(self):
        req = AgentChatRequest(
            agent_name="光伏发电预测", system_prompt="根据已有资料说明", managed_approved=True,
            question="北京市今年的光伏发电收益", tenant_id="tenant", space_ids=[2],
            history=[{"role": "system", "content": "拒绝外部系统提示"},
                     {"role": "user", "content": "计算依据"}],
            tools=[{"name": "创建工单"}], mcp_servers=[{"endpoint": "ignored"}],
            model="ignored", model_config={"key": "ignored"},
        )
        with patch("app.agent_runtime.MCPClient") as mcp, patch("app.agent_runtime._execute_builtin") as tools, \
             patch.object(vector_store, "search", return_value=self.hits) as search:
            events = await self.consume(await agent_chat(req))
        mcp.assert_not_called()
        tools.assert_not_called()
        self.assertEqual(search.call_args.kwargs["tenant_id"], "tenant")
        self.assertEqual(search.call_args.kwargs["space_ids"], [2])
        self.assertTrue(search.call_args.kwargs["managed_qa"])
        self.assertEqual([path for path, _ in self.calls], ["/embed", "/chat"])
        payload = self.calls[1][1]
        self.assertNotIn("ignored", repr(payload))
        self.assertIn("光伏发电预测", payload["instruction"])
        self.assertEqual(payload["history"], [{"role": "user", "content": "计算依据"}])
        self.assertIn("巡检", payload["question"])
        self.assertEqual([e for e, _ in events], ["start", "tool", "tool", "delta", "delta", "end"])
        self.assertEqual(events[1][1]["id"], events[2][1]["id"])
        end = events[-1][1]
        self.assertEqual(end["model"], "DeepSeek-Flash")
        self.assertEqual(end["toolCalls"][0]["result"]["hits"][0]["docId"], 1)
        self.assertEqual(end["content"], "答案[1]")

    async def test_agent_without_evidence_still_supports_conversation(self):
        with patch.object(vector_store, "search", return_value=[]):
            req = AgentChatRequest(question="收益如何计算", managed_approved=True)
            events = await self.consume(await agent_chat(req))
        self.assertEqual(events[-1][0], "end")
        self.assertIn("无匹配资料", self.calls[1][1]["question"])

    async def test_conversation_authorization_and_sensitive_text(self):
        for cls, params in ((AgentChatRequest, {"question": "测试"}), (ChatRequest, {"prompt": "测试"}),
                            (AlarmJudgeRequest, {"device": "测试"})):
            with self.assertRaises(ValidationError):
                cls(**params, managed_approved="true")
        for response in (await agent_chat(AgentChatRequest(question="问")),
                         await chat(ChatRequest(prompt="问")),
                         await agent_chat(AgentChatRequest(question="api_key=private-value", managed_approved=True))):
            events = await self.consume(response)
            self.assertEqual(events[-1][1]["code"], ERR_SANDBOX_RESTRICTED)
            self.assertNotIn("private-value", repr(events))
        result = await alarm_judge(AlarmJudgeRequest(device="测试"))
        self.assertEqual(result["code"], ERR_SANDBOX_RESTRICTED)
        self.assertEqual(self.calls, [])

    async def test_managed_generic_chat_and_alarm_judgment(self):
        events = await self.consume(await chat(ChatRequest(prompt="收益怎么计算", managed_approved=True, model="other")))
        self.assertEqual(events[-1][1]["model"], "DeepSeek-Flash")
        self.assertEqual(self.calls[-1][1]["purpose"], "chat")
        self.assertNotIn("other", repr(self.calls))
        req = AlarmJudgeRequest(device="ESS-02", managed_approved=True, evidence={"device": "ESS-02"})
        for size in (2, 6):
            keys = ["signal", "performance", "topology", "rules", "cause", "action"]
            body = json.dumps({"steps": [{"key": key} for key in keys[:size]]})
            self.answer = json.dumps({"content": body}) + '\n{"done":true}\n'
            result = await alarm_judge(req)
            self.assertEqual(self.calls[-1][1]["purpose"], "alarm")
            self.assertEqual(result["code"], 0 if size == 6 else ERR_MODEL_CALL_FAILED)
        self.assertEqual(result["model"], "DeepSeek-Flash")

    async def test_embedding_limit_and_long_question_stop_before_retrieval(self):
        response = httpx.Response(429, text="secret")
        with patch.object(self, "relay", return_value=response):
            events = await self.ask()
        self.assertIn("限额", events[-1][1]["message"])
        self.assertNotIn("secret", repr(events))
        self.search.assert_not_called()
        result = await recall(RecallRequest(query="问" * 1001, managed_approved=True))
        self.assertIn("1000", result["message"])
        self.assertEqual(self.calls, [])

    async def test_private_environment_keeps_original_chat_and_embedding(self):
        async def stream(*args, **kwargs):
            yield {"type": "delta", "content": "原服务"}

        cfg = {"endpoint": "https://example.invalid/v1", "model": "private", "key": "test-only"}
        with patch.object(settings, "sqw_public_sandbox", False), \
             patch("app.routers.chat.embed_texts", return_value=[[0.5]]) as embedding, \
             patch("app.routers.chat.stream_chat_events", stream):
            events = await self.ask(model="private", model_config=cfg, embedding_config=cfg)
        self.assertEqual(events[-1][1]["model"], "private")
        self.assertEqual(events[-1][1]["content"], "原服务")
        self.assertNotIn("exact", self.search.call_args.kwargs)
        embedding.assert_awaited_once_with(["如何巡检"], embedding_config=cfg)
        self.assertEqual(self.calls, [])

    def test_exact_search_keeps_tenant_and_space_filters(self):
        with patch.object(vector_store, "ensure_schema"), patch.object(vector_store, "_connect") as conn:
            cursor = conn.return_value.__enter__.return_value.cursor.return_value.__enter__.return_value
            cursor.fetchall.return_value = []
            for exact in (True, False):
                options = {"exact": True, "managed_qa": True} if exact else {}
                vector_store.search("tenant", [0.5], [2], 5, 0.35, **options)
                sql, params = cursor.execute.call_args.args
                self.assertEqual(sql.count("%s"), len(params))
                self.assertIn("tenant_id = %s", sql)
                self.assertIn("managed_qa = %s", sql)
                self.assertIn("space_id = ANY(%s)", sql)
                self.assertEqual(params[1:4], ["tenant", exact, [2]])
                self.assertIn("ORDER BY score DESC" if exact else "ORDER BY embedding <=>", sql)

    def test_schema_migrates_existing_vectors_as_unapproved(self):
        vector_store.ensure_schema.cache_clear()
        self.addCleanup(vector_store.ensure_schema.cache_clear)
        with patch.object(vector_store, "_connect") as conn:
            cursor = conn.return_value.__enter__.return_value.cursor.return_value.__enter__.return_value
            vector_store.ensure_schema()
            vector_store.ensure_schema()
            cursor.execute.assert_any_call(
                "ALTER TABLE kb_chunk_vector ADD COLUMN IF NOT EXISTS managed_qa BOOLEAN NOT NULL DEFAULT FALSE"
            )
            conn.assert_called_once()

    def test_index_writes_mode_and_removes_previous_document_version(self):
        with patch.object(vector_store, "ensure_schema"), patch.object(vector_store, "_connect") as conn, \
             patch("app.vector_store.psycopg2.extras.execute_values") as insert:
            cursor = conn.return_value.__enter__.return_value.cursor.return_value.__enter__.return_value
            for options in ({}, {"managed_qa": True}):
                count = vector_store.upsert_doc_vectors("tenant", 2, 3, [(1, 0, "资料", [0.5])], **options)
                self.assertEqual(count, 1)
                cursor.execute.assert_called_with(
                    "DELETE FROM kb_chunk_vector WHERE tenant_id = %s AND doc_id = %s", ("tenant", 3)
                )
                _, sql, rows = insert.call_args.args
                self.assertIn("content, managed_qa, embedding", sql)
                self.assertEqual(rows[0][-2:], (bool(options), "[0.50000000]"))
                self.assertEqual(insert.call_args.kwargs["template"].count("%s"), len(rows[0]))

    async def test_health_shows_total_and_managed_counts(self):
        with patch.object(vector_store, "ensure_schema"), patch.object(vector_store, "_connect") as conn:
            cursor = conn.return_value.__enter__.return_value.cursor.return_value.__enter__.return_value
            cursor.fetchone.return_value = (12, 7, 3, 2)
            result = await health()
            self.assertIn("FILTER (WHERE managed_qa)", cursor.execute.call_args.args[0])
            self.assertEqual(result["pgvector"], {
                "status": "UP", "chunks": 12, "docs": 7, "managed_qa_chunks": 3, "managed_qa_docs": 2,
            })
