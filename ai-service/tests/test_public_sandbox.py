"""公开演示模式的权限边界。所有外部调用都由 mock 隔离。"""

from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, patch

from app.config import Settings, settings
from app.errors import AIError, ERR_SANDBOX_RESTRICTED
from app.llm import complete_chat, embed_texts, embedding_available, llm_available
from app.mcp_client import MCPClient, MCPError
from app.workflow import WorkflowRunner


class PublicSandboxTests(IsolatedAsyncioTestCase):
    def setUp(self):
        mode = patch.object(settings, "sqw_public_sandbox", True)
        mode.start()
        self.addCleanup(mode.stop)

    def test_opt_in(self):
        self.assertFalse(Settings.model_fields["sqw_public_sandbox"].default)
        with patch.dict("os.environ", SQW_PUBLIC_SANDBOX="true"):
            self.assertTrue(Settings(_env_file=None).sqw_public_sandbox)

    async def test_mcp_stops_before_dispatch(self):
        with patch("app.mcp_client.httpx.AsyncClient") as http, \
             patch("app.mcp_client.asyncio.create_subprocess_exec") as spawn:
            for transport in ("stdio", "SSE", "Streamable HTTP"):
                with self.subTest(transport=transport):
                    client = MCPClient("sample", transport, "example")
                    with self.assertRaises(MCPError):
                        await client.connect()
                    with self.assertRaises(MCPError):
                        await client.list_tools()
            http.assert_not_called()
            spawn.assert_not_called()

    async def test_models_blocked_even_with_configuration(self):
        cfg = {"endpoint": "https://example.invalid/v1", "model": "sample", "key": "test-only"}
        with patch.object(settings, "llm_api_key", "test-only"), \
             patch("app.llm.litellm.acompletion") as llm, patch("app.llm.litellm.aembedding") as embed:
            self.assertFalse(settings.llm_configured)
            self.assertFalse(settings.embedding_configured)
            self.assertFalse(llm_available("sample", model_configs={"sample": cfg}))
            self.assertFalse(embedding_available(cfg))
            with self.assertRaises(AIError) as chat_error:
                await complete_chat([], model_config=cfg)
            with self.assertRaises(AIError) as vector_error:
                await embed_texts(["example"], cfg)
            for err in (chat_error, vector_error):
                self.assertEqual(err.exception.code, ERR_SANDBOX_RESTRICTED)
            llm.assert_not_called()
            embed.assert_not_called()
            with patch.object(settings, "sqw_public_sandbox", False):
                self.assertTrue(llm_available(model_config=cfg))
                self.assertTrue(embedding_available(cfg))

    async def test_http_blocked_but_builtin_workflow_still_runs(self):
        runner = WorkflowRunner({}, AsyncMock())
        state = {"inputs": {"title": "example"}}
        node = {"type": "http", "config": {"url": "https://example.invalid"}}
        with patch("app.workflow.httpx.AsyncClient") as http:
            with self.assertRaises(AIError) as err:
                await runner._execute_node(node, state)
            self.assertEqual(err.exception.code, ERR_SANDBOX_RESTRICTED)
            http.assert_not_called()
        with patch.object(runner, "_call_backend", return_value={"id": 123}) as internal:
            output, _ = await runner._execute_node({"type": "tool", "config": {"tool": "workorder"}}, state)
            self.assertEqual(internal.await_args.args, ("POST", "/api/workflow/tools/workorder"))
            self.assertEqual(output["workOrder"]["id"], 123)
        output, _ = await runner._execute_node({"type": "code"}, state)
        self.assertEqual(output["input"], state["inputs"])
