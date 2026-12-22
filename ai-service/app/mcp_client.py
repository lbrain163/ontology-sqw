"""MCP（Model Context Protocol）客户端。

支持三种传输：
- Streamable HTTP：直接向 Endpoint POST JSON-RPC 2.0，响应可为 JSON 或 SSE；
- SSE（旧版 HTTP+SSE）：GET 建立 SSE 流获取 messages 端点，再 POST JSON-RPC；
- stdio：以本地命令启动 MCP 服务，按行读写 JSON-RPC。

用于真实的连接测试、tools/list 发现与 tools/call 调用，不再只做 HTTP 探活。

主要流程（协议握手）：
1. 根据传输方式建立连接（HTTP 客户端 / SSE 长连接并等待 endpoint 事件 / 启动 stdio 子进程）；
2. 发送 ``initialize`` 请求协商协议版本并记录服务端返回的 protocolVersion；
3. 发送 ``notifications/initialized`` 通知完成握手；
4. 后续通过 ``tools/list`` 发现工具、通过 ``tools/call`` 调用工具。

与其他模块/后端/数据库的关系：
- ``routers/chat.py`` 的 /api/ai/mcp/test、/api/ai/mcp/tools 通过 ``test_mcp_server`` 做真实连接测试；
- ``agent_runtime.py`` 接入外部 MCP 服务并把发现的工具转为 Function Calling 工具；
- ``workflow.py`` 的 MCP 工具节点通过本客户端调用外部工具。
"""

import asyncio
import json
import logging
import os
import re
import shlex
import sys
import time
from typing import Any, Dict, List, Optional
from urllib.parse import urljoin

import httpx

from .config import settings

logger = logging.getLogger("ai-service.mcp")

# 客户端声明的 MCP 协议版本，握手时随 initialize 请求发送
PROTOCOL_VERSION = "2025-03-26"


class MCPError(Exception):
    """MCP 客户端异常：连接失败、协议错误、超时、JSON-RPC 错误等统一抛出本异常。"""

    pass


def _require_mcp_enabled() -> None:
    # 连接测试、工具发现和工作流共用此限制。HTTP RPC 还支持延迟创建客户端。
    if settings.sqw_public_sandbox:
        raise MCPError("公开演示环境未开放 MCP 连接和本地命令执行")


def _sanitize_tool_name(name: str) -> str:
    """将任意工具名清洗为可用于 Function Calling 的合法函数名。

    规则：
    - 非字母/数字/下划线/连字符的字符替换为下划线；
    - 空字符串或数字开头时补前缀 ``t_``；
    - 最长截断为 60 个字符。
    """
    cleaned = re.sub(r"[^a-zA-Z0-9_-]", "_", name or "tool")
    if not cleaned or cleaned[0].isdigit():
        cleaned = "t_" + cleaned
    return cleaned[:60]


class MCPClient:
    """MCP 协议客户端，支持 Streamable HTTP、旧版 HTTP+SSE 与 stdio 三种传输。

    实例内部维护：
    - HTTP 客户端（``_http``）与 SSE 专用客户端（``_sse_http``）；
    - 旧版 SSE 的响应对象、读取任务、messages 端点 URL 与“端点就绪”事件；
    - 旧版 SSE 下按 JSON-RPC 请求 ID 索引的待响应 Future 映射（``_pending``）；
    - Streamable HTTP 的会话 ID（``Mcp-Session-Id``）；
    - JSON-RPC 请求自增序号（``_req_seq``）；
    - stdio 子进程对象与请求串行化锁。
    """

    def __init__(
        self,
        name: str,
        transport: str,
        endpoint: str,
        auth_type: str = "",
        secret: str = "",
        timeout: float = 8.0,
    ):
        """初始化 MCP 客户端（不发起任何网络/进程操作）。

        参数：
            name: 服务名称，用于展示与日志。
            transport: 传输方式字符串（如 SSE、Streamable HTTP、stdio），默认 SSE。
            endpoint: HTTP/SSE 服务地址或 stdio 启动命令。
            auth_type: 鉴权类型（如 Bearer Token、API Key）。
            secret: 鉴权密钥。
            timeout: 单次请求超时时间（秒），默认 8 秒。
        """
        self.name = name or "mcp"
        self.transport = (transport or "SSE").strip()
        self.endpoint = (endpoint or "").strip()
        self.auth_type = auth_type or ""
        self.secret = secret or ""
        self.timeout = timeout
        # 握手成功后记录服务端协议版本
        self.protocol_version = ""
        # Streamable HTTP 使用的异步 HTTP 客户端
        self._http: Optional[httpx.AsyncClient] = None
        # 旧版 SSE 长连接使用的 HTTP 客户端（无总超时，仅连接超时 5 秒）
        self._sse_http: Optional[httpx.AsyncClient] = None
        # 旧版 SSE 流的上下文管理器与响应对象
        self._sse_cm = None
        self._sse_resp = None
        # 读取旧版 SSE 流后台任务
        self._sse_reader_task: Optional[asyncio.Task] = None
        # 旧版 SSE 握手返回的 messages 端点 URL（POST JSON-RPC 用）
        self._messages_url: Optional[str] = None
        # 标记旧版 SSE 是否已收到 endpoint 事件
        self._endpoint_ready = asyncio.Event()
        # 旧版 SSE 下等待响应的 JSON-RPC 请求：请求 ID → Future
        self._pending: Dict[Any, asyncio.Future] = {}
        # Streamable HTTP 服务端下发的会话 ID
        self._session_id: Optional[str] = None
        # JSON-RPC 请求 ID 自增序号
        self._req_seq = 0
        # stdio 子进程对象
        self._proc: Optional[asyncio.subprocess.Process] = None
        # stdio 请求串行锁，保证同一时刻只有一个请求在读写管道
        self._stdio_lock = asyncio.Lock()

    # ---------- 基础 ----------
    def _is_sse_legacy(self) -> bool:
        """判断是否为旧版 HTTP+SSE 传输：transport 含 sse 且不含 streamable。"""
        t = self.transport.lower()
        return "sse" in t and "streamable" not in t

    def _is_stdio(self) -> bool:
        """判断是否为 stdio 传输：transport 含 stdio。"""
        return "stdio" in self.transport.lower()

    def _headers(self) -> Dict[str, str]:
        """构造 HTTP 请求头，并根据 auth_type 注入鉴权信息。

        - 若配置了 secret：auth_type 含 bearer/token 时使用 ``Authorization: Bearer``；
          auth_type 含 key/api 时使用 ``X-API-Key``；其余默认按 Bearer 处理。
        """
        headers = {"Content-Type": "application/json"}
        if self.secret:
            auth = self.auth_type.lower()
            if "bearer" in auth or "token" in auth:
                headers["Authorization"] = f"Bearer {self.secret}"
            elif "key" in auth or "api" in auth:
                headers["X-API-Key"] = self.secret
            else:
                headers["Authorization"] = f"Bearer {self.secret}"
        return headers

    def _next_id(self) -> int:
        """生成下一个 JSON-RPC 请求 ID（自增整数）。"""
        self._req_seq += 1
        return self._req_seq

    async def connect(self) -> None:
        """建立传输连接并完成 MCP initialize 握手。

        根据 transport 选择：
        - stdio：启动本地子进程；
        - 旧版 SSE：GET 建立 SSE 流并等待 endpoint 事件；
        - 其他（Streamable HTTP）：创建普通异步 HTTP 客户端。

        异常：
            MCPError: endpoint 为空、连接失败、SSE 握手超时或协议握手失败。
        """
        _require_mcp_enabled()
        if not self.endpoint:
            raise MCPError("MCP Endpoint 不能为空")
        if self._is_stdio():
            await self._connect_stdio()
        elif self._is_sse_legacy():
            await self._connect_sse()
        else:
            # Streamable HTTP：连接超时取 min(5s, 总超时)
            self._http = httpx.AsyncClient(
                timeout=httpx.Timeout(self.timeout, connect=min(5.0, self.timeout))
            )
        # 无论哪种传输，建立通道后都需执行 initialize 协议握手
        await self._initialize()

    async def close(self) -> None:
        """释放所有资源（幂等，不抛出异常）。

        依次：取消所有挂起请求 Future、取消 SSE 读取任务、关闭 SSE 响应与上下文、
        关闭两个 HTTP 客户端、终止 stdio 子进程（先 terminate，2 秒未退出则 kill）。
        """
        # 取消尚未完成的挂起请求，避免泄漏等待者
        for fut in list(self._pending.values()):
            if not fut.done():
                fut.cancel()
        self._pending.clear()
        if self._sse_reader_task:
            self._sse_reader_task.cancel()
            try:
                await self._sse_reader_task
            except Exception:  # noqa: BLE001
                pass
            self._sse_reader_task = None
        if self._sse_resp is not None:
            try:
                await self._sse_resp.aclose()
            except Exception:  # noqa: BLE001
                pass
            self._sse_resp = None
        if self._sse_cm is not None:
            try:
                await self._sse_cm.__aexit__(None, None, None)
            except Exception:  # noqa: BLE001
                pass
            self._sse_cm = None
        if self._sse_http is not None:
            try:
                await self._sse_http.aclose()
            except Exception:  # noqa: BLE001
                pass
            self._sse_http = None
        if self._http is not None:
            try:
                await self._http.aclose()
            except Exception:  # noqa: BLE001
                pass
            self._http = None
        if self._proc is not None:
            try:
                if self._proc.returncode is None:
                    # 先发送终止信号，等待最多 2 秒，超时则强制杀死
                    self._proc.terminate()
                    try:
                        await asyncio.wait_for(self._proc.wait(), timeout=2)
                    except asyncio.TimeoutError:
                        self._proc.kill()
            except Exception:  # noqa: BLE001
                pass
            self._proc = None

    # ---------- 协议握手 ----------
    async def _initialize(self) -> None:
        """执行 MCP 协议握手。

        1. 发送 ``initialize`` 请求，携带协议版本、空 capabilities 与客户端信息；
        2. 记录服务端返回的 protocolVersion（缺省沿用本地声明的版本）；
        3. 发送 ``notifications/initialized`` 通知，告知服务端客户端已就绪。
        """
        result = await self._request(
            "initialize",
            {
                "protocolVersion": PROTOCOL_VERSION,
                "capabilities": {},
                "clientInfo": {"name": "ontology-ai-service", "version": "1.0.0"},
            },
        )
        if isinstance(result, dict):
            self.protocol_version = str(result.get("protocolVersion") or PROTOCOL_VERSION)
        await self._notify("notifications/initialized", {})

    async def list_tools(self) -> List[Dict[str, Any]]:
        """调用 ``tools/list`` 发现服务端提供的工具。

        返回：
            规范化后的工具列表，每项包含 ``name``、``description``、``inputSchema``；
            inputSchema 兼容服务端返回的 inputSchema / input_schema / parameters 字段，
            缺省或非字典时补 ``{"type": "object", "properties": {}}``；
            名称为空的工具会被过滤。
        """
        result = await self._request("tools/list", {})
        tools = []
        if isinstance(result, dict) and isinstance(result.get("tools"), list):
            for item in result.get("tools") or []:
                if not isinstance(item, dict):
                    continue
                schema = item.get("inputSchema") or item.get("input_schema") or item.get("parameters")
                if not isinstance(schema, dict):
                    schema = {"type": "object", "properties": {}}
                tools.append(
                    {
                        "name": str(item.get("name") or ""),
                        "description": str(item.get("description") or ""),
                        "inputSchema": schema,
                    }
                )
        return [t for t in tools if t["name"]]

    async def call_tool(self, name: str, arguments: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
        """调用 ``tools/call`` 执行指定 MCP 工具。

        参数：
            name: 工具原始名称（非 Function Calling 清洗后的名称）。
            arguments: 工具参数；非字典时按空字典处理。

        返回：
            规范化结果字典：
            - ``content``: 原始 content 字段；
            - ``text``: 将 content 中 text 项或其他项序列化后用换行拼接的文本；
              若 content 为空则依次回退 structuredContent 或整个 result 的 JSON；
            - ``isError``: 服务端是否标记错误；
            - ``structuredContent``: 结构化内容（可能为 None）。
        """
        result = await self._request(
            "tools/call",
            {"name": name, "arguments": arguments if isinstance(arguments, dict) else {}},
        )
        if not isinstance(result, dict):
            return {"content": result, "isError": False}
        texts: List[str] = []
        content = result.get("content")
        # MCP 结果 content 通常为内容块数组，text 类型直接取文本，其余块转 JSON 字符串
        if isinstance(content, list):
            for item in content:
                if isinstance(item, dict):
                    if item.get("type") == "text" and item.get("text") is not None:
                        texts.append(str(item.get("text")))
                    else:
                        texts.append(json.dumps(item, ensure_ascii=False))
                else:
                    texts.append(str(item))
        elif content is not None:
            texts.append(str(content))
        elif result.get("structuredContent") is not None:
            # 无 content 时回退到结构化内容
            texts.append(json.dumps(result.get("structuredContent"), ensure_ascii=False))
        return {
            "content": content,
            "text": "\n".join(texts) if texts else json.dumps(result, ensure_ascii=False),
            "isError": bool(result.get("isError")),
            "structuredContent": result.get("structuredContent"),
        }

    # ---------- JSON-RPC 请求 ----------
    async def _request(self, method: str, params: Dict[str, Any]) -> Any:
        """发送需要响应的 JSON-RPC 请求，按传输方式分发到对应实现。"""
        _require_mcp_enabled()
        if self._is_stdio():
            return await self._stdio_rpc(method, params, notification=False)
        if self._is_sse_legacy():
            return await self._sse_rpc(method, params, notification=False)
        return await self._http_rpc(method, params, notification=False)

    async def _notify(self, method: str, params: Dict[str, Any]) -> None:
        """发送无需响应的 JSON-RPC 通知（不携带 id，不等待结果）。"""
        _require_mcp_enabled()
        if self._is_stdio():
            await self._stdio_rpc(method, params, notification=True)
        elif self._is_sse_legacy():
            await self._sse_rpc(method, params, notification=True)
        else:
            await self._http_rpc(method, params, notification=True)

    # ---------- Streamable HTTP ----------
    async def _http_rpc(self, method: str, params: Dict[str, Any], notification: bool) -> Any:
        """通过 Streamable HTTP 发送单次 JSON-RPC 请求。

        实现要点：
        - POST JSON-RPC 2.0 报文到 endpoint，Accept 同时声明 JSON 与 SSE；
        - 自动携带服务端下发的 ``Mcp-Session-Id`` 会话头，并回写响应中的会话 ID；
        - 响应 Content-Type 为 text/event-stream 时解析 SSE 文本找到对应请求 ID 的结果，
          否则按普通 JSON 解析；
        - 检查 HTTP 状态码与 JSON-RPC error 字段。

        参数：
            method: JSON-RPC 方法名。
            params: 请求参数。
            notification: 是否为通知（True 时无 id 且不解析响应体）。

        返回：
            请求的 ``result`` 字段（通知返回 None）。

        异常：
            MCPError: 网络错误、HTTP >= 400、响应解析失败或 JSON-RPC 错误。
        """
        if self._http is None:
            self._http = httpx.AsyncClient(
                timeout=httpx.Timeout(self.timeout, connect=min(5.0, self.timeout))
            )
        payload: Dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            payload["params"] = params
        req_id = None
        # 非通知请求分配自增 id，用于匹配响应
        if not notification:
            req_id = self._next_id()
            payload["id"] = req_id
        headers = self._headers()
        headers["Accept"] = "application/json, text/event-stream"
        # 若已获得会话 ID，则在后续请求中携带
        if self._session_id:
            headers["Mcp-Session-Id"] = self._session_id
        try:
            resp = await self._http.post(self.endpoint, json=payload, headers=headers)
        except httpx.HTTPError as exc:
            raise MCPError(f"HTTP 请求失败：{exc}") from exc
        # 记录/更新服务端下发的会话 ID（响应头大小写不敏感，做双重兼容）
        sid = resp.headers.get("mcp-session-id") or resp.headers.get("Mcp-Session-Id")
        if sid:
            self._session_id = sid
        if resp.status_code >= 400:
            raise MCPError(f"HTTP {resp.status_code}：{resp.text[:240]}")
        if notification:
            return None
        content_type = (resp.headers.get("content-type") or "").lower()
        try:
            if "text/event-stream" in content_type:
                # 服务端以 SSE 流形式返回 JSON-RPC 响应
                data = self._parse_sse_text(resp.text, req_id)
            else:
                data = resp.json()
        except Exception as exc:  # noqa: BLE001
            raise MCPError(f"响应解析失败：{exc}（{resp.text[:160]}）") from exc
        if not isinstance(data, dict):
            raise MCPError("MCP 响应格式不正确")
        if data.get("error"):
            err = data["error"]
            msg = err.get("message") if isinstance(err, dict) else str(err)
            raise MCPError(f"JSON-RPC 错误：{msg}")
        return data.get("result")

    @staticmethod
    def _parse_sse_text(text: str, req_id: Any) -> Dict[str, Any]:
        """从完整 SSE 文本响应中解析出匹配请求 ID 的 JSON-RPC 响应对象。

        解析规则：
        - 按空行分隔事件块，块内 ``event:`` 指定事件名，``data:`` 行拼接为 JSON 载荷；
        - 若某块 JSON 对象的 ``id`` 等于 req_id 则立即返回；
        - 否则记录最后一个成功解析的对象作为兜底；
        - 均未找到时抛出 MCPError。

        参数：
            text: 原始 SSE 响应文本。
            req_id: 期望匹配的 JSON-RPC 请求 ID。

        返回：
            解析出的 JSON-RPC 响应字典。

        异常：
            MCPError: 未找到可用的 JSON-RPC 结果。
        """
        event_name = "message"
        data_lines: List[str] = []
        last: Optional[Dict[str, Any]] = None
        blocks = text.replace("\r\n", "\n").split("\n")
        # 末尾追加空行以触发最后一个事件块的结算
        for line in blocks + [""]:
            if line == "":
                if data_lines:
                    raw = "\n".join(data_lines)
                    try:
                        obj = json.loads(raw)
                        if isinstance(obj, dict):
                            last = obj
                            # 精确匹配请求 ID 时直接返回
                            if req_id is not None and obj.get("id") == req_id:
                                return obj
                    except Exception:  # noqa: BLE001
                        pass
                event_name = "message"
                data_lines = []
                continue
            if line.startswith("event:"):
                event_name = line[6:].strip()
            elif line.startswith("data:"):
                d = line[5:]
                # 按 SSE 规范去掉 data 后可选的一个空格
                if d.startswith(" "):
                    d = d[1:]
                data_lines.append(d)
        if last is not None:
            return last
        raise MCPError("SSE 响应中未找到 JSON-RPC 结果")

    # ---------- 旧版 HTTP+SSE ----------
    async def _connect_sse(self) -> None:
        """建立旧版 HTTP+SSE 长连接并等待服务端下发 messages 端点。

        流程：
        1. 创建 SSE 长连接客户端（无总超时）与普通 POST 客户端；
        2. GET endpoint 并声明 Accept: text/event-stream，启动后台读取任务；
        3. 等待读取任务收到 ``endpoint`` 事件并设置 messages URL，超时为 min(5s, timeout)；
        4. 校验 messages URL 非空。

        异常：
            MCPError: SSE 连接失败、HTTP >= 400、握手超时或 endpoint 为空。
        """
        self._sse_http = httpx.AsyncClient(timeout=httpx.Timeout(None, connect=5.0))
        self._http = httpx.AsyncClient(
            timeout=httpx.Timeout(self.timeout, connect=min(5.0, self.timeout))
        )
        headers = self._headers()
        headers["Accept"] = "text/event-stream"
        self._sse_cm = self._sse_http.stream("GET", self.endpoint, headers=headers)
        try:
            self._sse_resp = await self._sse_cm.__aenter__()
        except httpx.HTTPError as exc:
            raise MCPError(f"SSE 连接失败：{exc}") from exc
        if self._sse_resp.status_code >= 400:
            raise MCPError(f"SSE 连接返回 HTTP {self._sse_resp.status_code}")
        # 后台持续读取 SSE 事件
        self._sse_reader_task = asyncio.create_task(self._sse_reader())
        try:
            await asyncio.wait_for(self._endpoint_ready.wait(), timeout=min(5.0, self.timeout))
        except asyncio.TimeoutError as exc:
            raise MCPError("SSE 握手超时：未收到 endpoint 事件") from exc
        if not self._messages_url:
            raise MCPError("SSE 握手失败：endpoint 为空")

    async def _sse_reader(self) -> None:
        """后台读取旧版 SSE 流，按 SSE 协议拼装事件并分发。

        - 空行表示一个事件结束，将累积的 data 行交给 ``_dispatch_sse``；
        - 记录 ``event:`` 名称；
        - 流异常关闭时仅记录调试日志，并置位 ``_endpoint_ready`` 防止握手永久等待。
        """
        event_name = "message"
        data_lines: List[str] = []
        try:
            async for line in self._sse_resp.aiter_lines():
                if line == "":
                    if data_lines:
                        await self._dispatch_sse(event_name, "\n".join(data_lines))
                    event_name = "message"
                    data_lines = []
                    continue
                if line.startswith("event:"):
                    event_name = line[6:].strip()
                elif line.startswith("data:"):
                    d = line[5:]
                    if d.startswith(" "):
                        d = d[1:]
                    data_lines.append(d)
        except asyncio.CancelledError:
            raise
        except Exception as exc:  # noqa: BLE001
            logger.debug("MCP SSE stream closed: %s", exc)
            self._endpoint_ready.set()

    async def _dispatch_sse(self, event_name: str, raw: str) -> None:
        """分发单个 SSE 事件。

        - ``endpoint`` 事件：用 urljoin 将返回的相对路径解析为 messages 端点绝对 URL，
          并置位端点就绪事件；
        - 其他事件：尝试解析为 JSON-RPC 响应，按 ``id`` 找到等待中的 Future 并设置结果。

        参数：
            event_name: SSE 事件名。
            raw: 事件 data 原始文本。
        """
        if event_name == "endpoint":
            self._messages_url = urljoin(self.endpoint, raw.strip())
            self._endpoint_ready.set()
            return
        try:
            obj = json.loads(raw)
        except Exception:  # noqa: BLE001
            return
        if not isinstance(obj, dict):
            return
        msg_id = obj.get("id")
        if msg_id is None:
            return
        # 将响应交给对应请求的等待者
        fut = self._pending.pop(msg_id, None)
        if fut is not None and not fut.done():
            fut.set_result(obj)

    async def _sse_rpc(self, method: str, params: Dict[str, Any], notification: bool) -> Any:
        """通过旧版 HTTP+SSE 的 messages 端点发送 JSON-RPC 请求并等待响应。

        请求通过 POST 发送到 messages URL，响应则经由 SSE 长连接异步推送回来；
        非通知请求会注册 Future 并等待超时，超时后清理挂起项。

        参数：
            method: JSON-RPC 方法名。
            params: 请求参数。
            notification: 是否为通知。

        返回：
            请求的 ``result`` 字段（通知返回 None）。

        异常：
            MCPError: 端点未建立、网络失败、HTTP >= 400、响应超时或 JSON-RPC 错误。
        """
        if not self._messages_url:
            raise MCPError("SSE 尚未建立 messages 端点")
        if self._http is None:
            self._http = httpx.AsyncClient(
                timeout=httpx.Timeout(self.timeout, connect=min(5.0, self.timeout))
            )
        payload: Dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            payload["params"] = params
        req_id = None
        fut: Optional[asyncio.Future] = None
        if not notification:
            req_id = self._next_id()
            payload["id"] = req_id
            # 先注册 Future，确保 SSE 推送先于 POST 返回时也能被接收
            fut = asyncio.get_running_loop().create_future()
            self._pending[req_id] = fut
        try:
            resp = await self._http.post(self._messages_url, json=payload, headers=self._headers())
        except httpx.HTTPError as exc:
            if fut:
                self._pending.pop(req_id, None)
            raise MCPError(f"SSE 消息发送失败：{exc}") from exc
        if resp.status_code >= 400:
            if fut:
                self._pending.pop(req_id, None)
            raise MCPError(f"SSE 消息端点返回 HTTP {resp.status_code}")
        if notification:
            return None
        try:
            msg = await asyncio.wait_for(fut, timeout=self.timeout)
        except asyncio.TimeoutError as exc:
            self._pending.pop(req_id, None)
            raise MCPError("SSE JSON-RPC 响应超时") from exc
        if isinstance(msg, dict) and msg.get("error"):
            err = msg["error"]
            emsg = err.get("message") if isinstance(err, dict) else str(err)
            raise MCPError(f"JSON-RPC 错误：{emsg}")
        return msg.get("result") if isinstance(msg, dict) else None

    # ---------- stdio ----------
    async def _connect_stdio(self) -> None:
        """启动 stdio MCP 本地子进程。

        处理逻辑：
        - endpoint 不能是目录，应为可执行命令（如 ``python server.py``）；
        - 使用 shlex 拆分命令并去除引号；拆分失败时按空白切分；
        - 若首个参数是 .py 脚本，则自动前置当前 Python 解释器；
        - 以 stdin/stdout/stderr 管道方式创建异步子进程。

        异常：
            MCPError: endpoint 为目录、命令为空或进程启动失败。
        """
        if os.path.isdir(self.endpoint):
            raise MCPError("stdio MCP Endpoint 不能是目录，请填写可执行命令（如 python server.py）")
        try:
            parts = shlex.split(self.endpoint, posix=False)
        except ValueError:
            parts = self.endpoint.split()
        parts = [p.strip('"').strip("'") for p in parts if p.strip()]
        if not parts:
            raise MCPError("stdio MCP 命令不能为空")
        # 直接给出 .py 脚本时自动用当前 Python 解释器执行
        if parts[0].lower().endswith(".py"):
            parts = [sys.executable] + parts
        try:
            self._proc = await asyncio.create_subprocess_exec(
                *parts,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
        except Exception as exc:  # noqa: BLE001
            raise MCPError(f"启动 stdio MCP 进程失败：{exc}") from exc

    async def _stdio_rpc(self, method: str, params: Dict[str, Any], notification: bool) -> Any:
        """通过 stdio 管道发送 JSON-RPC 请求并按行读取响应。

        实现要点：
        - 以换行分隔的 JSON 文本写入子进程 stdin；
        - 使用 ``_stdio_lock`` 串行化请求，避免多请求响应错乱；
        - 循环读取 stdout 行，跳过空行、非 JSON 行与 id 不匹配的响应（如服务端通知）；
        - 整个等待过程共享一个总超时 deadline。

        参数：
            method: JSON-RPC 方法名。
            params: 请求参数。
            notification: 是否为通知（通知发送后立即返回）。

        返回：
            请求的 ``result`` 字段（通知返回 None）。

        异常：
            MCPError: 进程未启动、写入失败、响应超时、进程退出或 JSON-RPC 错误。
        """
        if self._proc is None or self._proc.stdin is None or self._proc.stdout is None:
            raise MCPError("stdio MCP 进程未启动")
        payload: Dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            payload["params"] = params
        req_id = None
        if not notification:
            req_id = self._next_id()
            payload["id"] = req_id
        line = json.dumps(payload, ensure_ascii=False) + "\n"
        async with self._stdio_lock:
            try:
                self._proc.stdin.write(line.encode("utf-8"))
                await self._proc.stdin.drain()
            except Exception as exc:  # noqa: BLE001
                raise MCPError(f"写入 stdio MCP 失败：{exc}") from exc
            if notification:
                return None
            deadline = time.monotonic() + self.timeout
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise MCPError("stdio MCP 响应超时")
                try:
                    raw = await asyncio.wait_for(self._proc.stdout.readline(), timeout=remaining)
                except asyncio.TimeoutError as exc:
                    raise MCPError("stdio MCP 响应超时") from exc
                if not raw:
                    raise MCPError("stdio MCP 进程已退出")
                text = raw.decode("utf-8", errors="replace").strip()
                if not text:
                    continue
                try:
                    msg = json.loads(text)
                except Exception:  # noqa: BLE001
                    # 忽略非 JSON 输出行（如日志）
                    continue
                if not isinstance(msg, dict):
                    continue
                # 忽略通知或其它请求的响应，只处理 id 匹配的响应
                if msg.get("id") != req_id:
                    continue
                if msg.get("error"):
                    err = msg["error"]
                    emsg = err.get("message") if isinstance(err, dict) else str(err)
                    raise MCPError(f"JSON-RPC 错误：{emsg}")
                return msg.get("result")


async def test_mcp_server(
    transport: str,
    endpoint: str,
    auth_type: str = "",
    secret: str = "",
    name: str = "",
) -> Dict[str, Any]:
    """真实连接 MCP 服务并拉取 tools/list。

    流程：
    1. 创建 MCPClient 并调用 connect() 完成握手；
    2. 调用 list_tools() 获取工具清单；
    3. 统计耗时并返回成功结果；
    4. 任意异常时捕获并返回失败结果（不向上抛出）；
    5. 无论成功失败都在 finally 中关闭客户端释放连接/进程。

    参数：
        transport: 传输方式。
        endpoint: 服务地址或 stdio 命令。
        auth_type: 鉴权类型。
        secret: 鉴权密钥。
        name: 服务名称。

    返回：
        包含 code、ok、status、message、protocol、tools、elapsedMs 的结果字典；
        失败时 ok=False、status="disconnected"、tools 为空列表。
    """
    client = MCPClient(name=name, transport=transport, endpoint=endpoint, auth_type=auth_type, secret=secret)
    started = time.perf_counter()
    try:
        await client.connect()
        tools = await client.list_tools()
        elapsed = int((time.perf_counter() - started) * 1000)
        return {
            "code": 0,
            "ok": True,
            "status": "connected",
            "message": f"MCP 连接成功，发现 {len(tools)} 个工具",
            "protocol": client.protocol_version,
            "tools": tools,
            "elapsedMs": elapsed,
        }
    except Exception as exc:  # noqa: BLE001
        logger.info("MCP test failed endpoint=%s err=%s", endpoint, exc)
        elapsed = int((time.perf_counter() - started) * 1000)
        return {
            "code": 0,
            "ok": False,
            "status": "disconnected",
            "message": f"MCP 连接失败：{exc}",
            "protocol": client.protocol_version,
            "tools": [],
            "elapsedMs": elapsed,
        }
    finally:
        await client.close()


def make_tool_function_name(server_id: Any, tool_name: str) -> str:
    """生成 MCP 工具在 Function Calling 中的唯一函数名。

    命名规则：``mcp_{server_id}_{tool_name}``，并经 ``_sanitize_tool_name`` 清洗为合法函数名。

    参数：
        server_id: MCP 服务标识。
        tool_name: 工具原始名称。

    返回：
        清洗后的函数名（最长 60 字符）。
    """
    return _sanitize_tool_name(f"mcp_{server_id}_{tool_name}")
