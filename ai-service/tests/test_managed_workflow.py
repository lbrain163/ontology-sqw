"""受控工作流的路由、授权、检索、模型以及检查点恢复。所有推理和向量查询均在本地模拟。"""

import json
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from pydantic import ValidationError

from app import managed_qa
from app.config import settings
from app.errors import AIError, ERR_SANDBOX_RESTRICTED
from app.routers.workflow import preview_workflow_llm, resume_workflow, run_workflow
from app.schemas import WorkflowPreviewRequest, WorkflowResumeRequest, WorkflowRunRequest
from app.sse import sse_event
from app.workflow import WorkflowRunner


def graph(*nodes):
    chain = [{"id": "start", "type": "start"}, *nodes, {"id": "end", "type": "end"}]
    return {"nodes": chain,
            "edges": [{"source": a["id"], "target": b["id"]} for a, b in zip(chain, chain[1:])]}


async def stream(response):
    return [(item["event"], json.loads(item["data"])) async for item in response.body_iterator]


class ManagedWorkflowTest(IsolatedAsyncioTestCase):
    def setUp(self):
        mode = patch.multiple(settings, sqw_public_sandbox=True, sqw_qa_token="a" * 64)
        mode.start()
        self.addCleanup(mode.stop)
        self.approval = dict(tenant_id="test-tenant", managed_approved=True)
        self.inputs = {
            "tenantId": "forged", "managed_approved": True, "question": "ESS-02 的工单？",
            "model_config": {"key": "private"}, "mcp_servers": [{"secret": "private"}],
            "metadata": {"managed_approved": True}, "tools": [{"conn": "private"}],
            "sensor": {"apiKey": "private", "name": "ESS-02"},
            "history": [{"role": "system", "content": "private"}, {"role": "user", "content": "告警"}],
        }
        self.llm = {"id": "chat", "type": "llm", "config": {"model": "ignored"}}
        self.kb = {"id": "kb", "type": "kb", "config": {"spaceIds": [2], "topK": 3}}
        self.sent = []

        async def chat(messages, *, purpose):
            self.sent.append((messages, purpose))
            yield {"type": "delta", "content": "WO"}
            yield {"type": "delta", "content": "2290"}

        for name, replacement in (
            ("chat_events", chat),
            ("retrieve", AsyncMock(return_value=[{"content": "工单 WO2290"}])),
        ):
            mock = patch.object(managed_qa, name, replacement)
            mock.start()
            self.addCleanup(mock.stop)

    async def test_run_and_preview_share_retrieval_and_sanitized_messages(self):
        args = dict(definition=graph(self.kb, self.llm), inputs=self.inputs, **self.approval)
        preview = await preview_workflow_llm(WorkflowPreviewRequest(node_id="chat", **args))
        self.assertEqual(self.sent, [])
        self.assertEqual(preview["modelSource"], "managed")
        self.assertEqual(preview["model"], managed_qa.MODEL)
        self.assertTrue(preview["modelConfigResolved"])
        self.assertEqual(preview["contextCounts"]["kb"], 1)
        self.assertIn("工单 WO2290", preview["user"])
        self.assertIn("ESS-02 的工单", preview["user"])
        self.assertNotIn("private", str(preview["messages"]))
        self.assertNotIn("forged", str(preview["messages"]))
        events = await stream(await run_workflow(WorkflowRunRequest(**args)))
        self.assertEqual(events[-1][0], "end", events[-1])
        self.assertEqual(events[-1][1]["output"]["content"], "WO2290")
        self.assertEqual([d["content"] for e, d in events if e == "delta"], ["WO", "2290"])
        self.assertEqual(self.sent, [(preview["messages"], "workflow")])
        self.assertEqual(managed_qa.retrieve.await_count, 2)
        for call in managed_qa.retrieve.await_args_list:
            req = call.args[0]
            self.assertEqual((req.tenant_id, req.space_ids, req.top_k), ("test-tenant", [2], 3))
            self.assertTrue(req.managed_approved)
            self.assertIsNone(req.embedding_config)

    async def test_builtin_search_and_agent_nodes_use_backend_scope(self):
        runner = WorkflowRunner({}, AsyncMock(), **self.approval)
        state = {"inputs": self.inputs}
        output, _ = await runner._execute_node(
            {"type": "tool", "config": {"tool": "kb_search", "query": "{{question}}", "spaceIds": [2]}},
            state,
        )
        self.assertEqual(output["count"], 1)
        req = managed_qa.retrieve.await_args.args[0]
        self.assertEqual((req.tenant_id, req.space_ids, req.query), ("test-tenant", [2], self.inputs["question"]))

        async def agent(payload):
            self.assertTrue(payload["managed_approved"])
            self.assertEqual(payload["tenant_id"], "test-tenant")
            self.assertEqual(payload["model"], managed_qa.MODEL)
            self.assertIsNone(payload["model_config"])
            self.assertEqual((payload["tools"], payload["mcp_servers"]), ([], []))
            self.assertNotIn("private", payload["question"])
            yield sse_event("end", {"content": "完成"})

        with patch("app.workflow.run_agent_stream", agent):
            result, _ = await runner._execute_node(
                {"type": "agent_auto", "config": {"userPrompt": "{{input}}", "model": "ignored"}}, state,
            )
        self.assertEqual(result["content"], "完成")
        self.assertEqual(result["model"], managed_qa.MODEL)

    async def test_nested_authorization_and_model_overrides_cannot_enable_relay(self):
        for schema, extra in (
            (WorkflowRunRequest, {}), (WorkflowPreviewRequest, {"node_id": "chat"}),
            (WorkflowResumeRequest, {"thread_id": "wf-test"}),
        ):
            with self.assertRaises(ValidationError):
                schema(definition={}, managed_approved="true", **extra)
        for opts in ({"tenant_id": "test-tenant"}, {"managed_approved": True}):
            runner = WorkflowRunner({}, AsyncMock(), **opts)
            for node in (self.llm, self.kb):
                with self.assertRaises(AIError):
                    await runner._execute_node(node, {"inputs": self.inputs})
        self.assertEqual(self.sent, [])
        managed_qa.retrieve.assert_not_awaited()

    async def test_resume_and_sandbox_restrictions(self):
        args = dict(definition=graph({"id": "gate", "type": "approval"}, self.llm),
                    thread_id="wf-test-gate", **self.approval)
        first = await stream(await run_workflow(WorkflowRunRequest(inputs=self.inputs, **args)))
        self.assertEqual(first[-1][1]["status"], "pending_approval")
        for override in (dict(tenant_id="other-tenant"), dict(managed_approved=False)):
            denied = await stream(await resume_workflow(
                WorkflowResumeRequest(**{**args, **override}, decision={"approved": True}),
            ))
            self.assertEqual(denied[-1][0], "error")
        self.assertEqual(self.sent, [])
        second = await stream(await resume_workflow(WorkflowResumeRequest(decision={"approved": True}, **args)))
        self.assertEqual(second[-1][1]["output"]["content"], "WO2290")
        self.assertEqual(len(self.sent), 1)
        runner = WorkflowRunner({}, AsyncMock(), **self.approval)
        with self.assertRaises(AIError) as error:
            await runner._execute_node({"type": "http", "config": {"url": "https://example.invalid"}}, {})
        self.assertEqual(error.exception.code, ERR_SANDBOX_RESTRICTED)

    async def test_self_hosted_keeps_custom_model(self):
        async def custom(messages, **kwargs):
            self.assertEqual(kwargs["model"], "ignored")
            yield {"type": "delta", "content": "本地"}

        with patch.object(settings, "sqw_public_sandbox", False), patch("app.workflow.stream_chat_events", custom):
            runner = WorkflowRunner({}, AsyncMock(), **self.approval)
            output, _ = await runner._execute_node(self.llm, {"inputs": {"question": "测试"}})
            self.assertEqual(output["content"], "本地")
        self.assertEqual(self.sent, [])
