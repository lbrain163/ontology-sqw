"""自建 HTTP 工具执行器与工作流 tool 节点自建工具分流测试（P1-01 / T10 / T22）。"""

import json
import unittest
from urllib.parse import quote
from unittest.mock import AsyncMock, patch

import httpx

from app import tool_http
from app.config import settings
from app.errors import AIError, ERR_SANDBOX_RESTRICTED
from app.workflow import WorkflowRunner


def _mock_transport(handler):
    """构造 MockTransport，并返回用于替换 _build_client 的工厂函数。"""
    transport = httpx.MockTransport(handler)

    def _build(timeout):
        return httpx.AsyncClient(transport=transport, timeout=timeout)

    return _build


class HttpToolTests(unittest.IsolatedAsyncioTestCase):
    async def test_renders_template_headers_auth_and_json_body(self):
        """URL、请求头、请求体模板均按上下文与参数渲染，Bearer 鉴权自动写入 Authorization。"""
        captured = {}

        def handler(request: httpx.Request) -> httpx.Response:
            captured["method"] = request.method
            captured["url"] = str(request.url)
            captured["headers"] = dict(request.headers)
            captured["body"] = json.loads(request.content.decode("utf-8"))
            return httpx.Response(200, json={"ok": True, "ticket": "WO-1"})

        tool = {
            "id": 7,
            "name": "外部工单接口",
            "toolType": "HTTP",
            "endpoint": "https://api.example.com/tickets/{{deviceId}}?q={{question}}",
            "method": "POST",
            "headers": json.dumps({"X-Trace": "flow-{{traceId}}", "Content-Type": "application/json"}),
            "bodyTemplate": json.dumps({"title": "{{question}}", "owner": "{{owner}}"}),
            "authType": "bearer",
            "authValue": "secret-token",
            "timeoutMs": 5000,
        }
        with patch.object(settings, "sqw_public_sandbox", False), \
                patch.object(tool_http, "_build_client", _mock_transport(handler)):
            ok, result, error = await tool_http.call_http_tool(
                tool,
                {"owner": "值班员甲", "deviceId": "D-9"},
                {"question": "备电时长不足", "traceId": "t-1"},
            )
        self.assertTrue(ok, error)
        self.assertEqual(error, "")
        self.assertEqual(result["status"], 200)
        self.assertEqual(result["body"]["ticket"], "WO-1")
        self.assertEqual(captured["method"], "POST")
        self.assertEqual(
            captured["url"],
            "https://api.example.com/tickets/D-9?q=" + quote("备电时长不足"),
        )
        self.assertEqual(captured["headers"]["x-trace"], "flow-t-1")
        self.assertEqual(captured["headers"]["authorization"], "Bearer secret-token")
        self.assertEqual(captured["body"], {"title": "备电时长不足", "owner": "值班员甲"})

    async def test_non_2xx_returns_failure_with_status(self):
        """外部接口返回非 2xx 时返回失败三元组，并保留状态码与响应体便于排查。"""
        def handler(request: httpx.Request) -> httpx.Response:
            return httpx.Response(500, json={"msg": "boom"})

        tool = {"id": 8, "name": "故障接口", "toolType": "HTTP", "endpoint": "https://api.example.com/x"}
        with patch.object(settings, "sqw_public_sandbox", False), \
                patch.object(tool_http, "_build_client", _mock_transport(handler)):
            ok, result, error = await tool_http.call_http_tool(tool, {}, {})
        self.assertFalse(ok)
        self.assertEqual(result["status"], 500)
        self.assertIn("500", error)
        self.assertIn("故障接口", error)

    async def test_sandbox_blocks_external_call_without_request(self):
        """公开演示环境直接拒绝，不发起任何外部请求。"""
        called = {"count": 0}

        def handler(request: httpx.Request) -> httpx.Response:  # pragma: no cover - 不应被触发
            called["count"] += 1
            return httpx.Response(200)

        tool = {"id": 9, "name": "外呼", "toolType": "HTTP", "endpoint": "https://api.example.com/x"}
        with patch.object(settings, "sqw_public_sandbox", True), \
                patch.object(tool_http, "_build_client", _mock_transport(handler)):
            ok, result, error = await tool_http.call_http_tool(tool, {}, {})
        self.assertFalse(ok)
        self.assertIn("公开演示环境", error)
        self.assertEqual(called["count"], 0)

    async def test_workflow_tool_node_executes_selected_custom_tool(self):
        """工作流 tool 节点通过 tool:<id> 选择自建 HTTP 工具并返回真实请求结果。"""

        def handler(request: httpx.Request) -> httpx.Response:
            return httpx.Response(200, json={"rows": [{"name": "设备A"}]})

        runner = WorkflowRunner({}, AsyncMock())
        inputs = {
            "question": "查询设备A",
            "tools": [
                {
                    "id": 12,
                    "name": "设备查询接口",
                    "toolType": "HTTP",
                    "endpoint": "https://api.example.com/devices",
                    "method": "GET",
                    "headers": "",
                    "authType": "none",
                    "authValue": "",
                    "paramsSchema": "",
                    "timeoutMs": 10000,
                }
            ],
        }
        with patch.object(settings, "sqw_public_sandbox", False), \
                patch.object(tool_http, "_build_client", _mock_transport(handler)):
            output, _ = await runner._execute_node(
                {"id": "t1", "type": "tool", "config": {"tool": "tool:12"}},
                {"inputs": inputs},
            )
        self.assertEqual(output["tool"], "设备查询接口")
        self.assertEqual(output["toolId"], 12)
        self.assertEqual(output["result"]["status"], 200)
        self.assertEqual(output["result"]["body"]["rows"][0]["name"], "设备A")

    async def test_workflow_tool_node_rejects_missing_or_sandboxed_custom_tool(self):
        """未启用的工具 ID 直接报错；沙箱模式下选中自建工具返回 60006/403。"""
        runner = WorkflowRunner({}, AsyncMock())
        with self.assertRaises(AIError) as missing:
            await runner._execute_node(
                {"id": "t1", "type": "tool", "config": {"tool": "tool:999"}},
                {"inputs": {"tools": []}},
            )
        self.assertIn("工具不存在或未启用", missing.exception.message)

        tool = {"id": 12, "name": "设备查询接口", "toolType": "HTTP", "endpoint": "https://api.example.com/devices"}
        with patch.object(settings, "sqw_public_sandbox", True):
            with self.assertRaises(AIError) as blocked:
                await runner._execute_node(
                    {"id": "t1", "type": "tool", "config": {"tool": "tool:12"}},
                    {"inputs": {"tools": [tool]}},
                )
        self.assertEqual(blocked.exception.code, ERR_SANDBOX_RESTRICTED)
        self.assertEqual(blocked.exception.http_status, 403)
