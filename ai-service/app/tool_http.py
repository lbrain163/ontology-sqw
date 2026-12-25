"""自建 HTTP 工具执行器（P1-01 / T10 / T22）。

职责：
- 执行平台「工具与模型」中配置的自建 HTTP 工具：按配置的 URL、方法、请求头、请求体模板与鉴权方式发起请求；
- URL、请求头、请求体均支持 ``{{变量}}`` 模板渲染，变量来自工作流上下文（question 等）与工具调用参数；
- 统一返回 ``(success, result, error_message)`` 三元组，供工作流 tool 节点与智能体 Function Calling 复用；
- 在公开演示环境（``SQW_PUBLIC_SANDBOX=true``）下直接拒绝外呼，返回沙箱受限错误，避免绕过出口限制。

与其它模块的关系：
- ``workflow.py`` 的 tool 节点在识别到 ``tool:<id>`` 配置后调用本模块；
- ``agent_runtime.py`` 将自建 HTTP 工具注册为函数后，通过本模块执行真实请求。
"""

from __future__ import annotations

import json
import logging
import re
from typing import Any, Dict, Tuple

import httpx

from .config import settings

logger = logging.getLogger(__name__)

# 模板占位符：{{ 变量名 }}，变量名允许字母、数字、下划线、中划线与点号（点号表示嵌套取值）
_TEMPLATE_PATTERN = re.compile(r"\{\{\s*([\w.\-]+)\s*\}\}")


def render_tool_template(text: Any, data: Dict[str, Any]) -> Any:
    """渲染工具配置中的 ``{{变量}}`` 模板。

    参数：
        text: 待渲染的原始文本；非字符串或未包含占位符时原样返回。
        data: 渲染数据字典，支持 ``a.b`` 形式的嵌套取值。

    返回：
        渲染后的字符串；找不到的变量替换为空字符串，避免把字面量 ``{{x}}`` 发给外部服务。
    """
    if not isinstance(text, str) or "{{" not in text:
        return text

    def _replace(match: re.Match) -> str:
        # 逐级按点号向下取值，任意一层缺失都返回空字符串
        current: Any = data
        for part in match.group(1).split("."):
            if isinstance(current, dict) and part in current:
                current = current[part]
            else:
                return ""
        return "" if current is None else str(current)

    return _TEMPLATE_PATTERN.sub(_replace, text)


def _build_client(timeout: float) -> httpx.AsyncClient:
    """构造 HTTP 客户端；独立成函数便于单元测试注入 MockTransport。"""
    return httpx.AsyncClient(timeout=timeout)


async def call_http_tool(
    tool: Dict[str, Any], args: Dict[str, Any], context: Dict[str, Any]
) -> Tuple[bool, Dict[str, Any], str]:
    """执行一次自建 HTTP 工具调用。

    参数：
        tool: 工具配置字典，字段兼容平台下发的 camelCase 与 snake_case：
            name、endpoint/url、method/http_method、headers（字典或 JSON 字符串）、
            body/bodyTemplate、authType/auth_type、authValue/auth_value、timeoutMs/timeout_ms。
        args: 模型或节点传入的工具参数（参与模板渲染）。
        context: 执行上下文（question、tenant_id、节点变量等）。

    返回：
        ``(success, result, error_message)``：
        - 成功：result 含 status、url、body（JSON 或截断文本）；
        - 失败：success=False，error_message 为中文错误说明，result 尽量保留 status/url 便于排查。

    副作用：
        发起一次外部 HTTP 请求（公开演示环境直接拒绝，不发起请求）。
    """
    # 1. 沙箱拦截：公开演示环境禁止任何自定义外部连接
    if settings.sqw_public_sandbox:
        message = "公开演示环境未开放自定义 HTTP 工具调用"
        return False, {"error": message}, message

    name = str(tool.get("name") or tool.get("id") or "HTTP 工具")
    endpoint = str(tool.get("endpoint") or tool.get("endpoint_url") or "").strip()
    if not endpoint:
        message = f"HTTP 工具「{name}」未配置请求地址"
        return False, {"error": message}, message

    # 2. 合并渲染数据：上下文 + 调用参数，参数优先级更高；同时提供 params 整体引用
    data: Dict[str, Any] = {}
    if isinstance(context, dict):
        data.update(context)
    if isinstance(args, dict):
        data.update(args)
    data.setdefault("params", args if isinstance(args, dict) else {})

    method = str(tool.get("method") or tool.get("http_method") or "GET").upper()
    url = str(render_tool_template(endpoint, data))
    if not (url.startswith("http://") or url.startswith("https://")):
        message = f"HTTP 工具「{name}」的请求地址必须以 http:// 或 https:// 开头"
        return False, {"error": message, "url": url}, message

    # 3. 请求头：支持字典或 JSON 字符串，逐项模板渲染后去除空键
    raw_headers = tool.get("headers") if tool.get("headers") is not None else tool.get("headers_json")
    if isinstance(raw_headers, str):
        try:
            raw_headers = json.loads(raw_headers) if raw_headers.strip() else {}
        except Exception:  # noqa: BLE001
            raw_headers = {}
    headers: Dict[str, str] = {}
    if isinstance(raw_headers, dict):
        for key, value in raw_headers.items():
            header_name = str(key).strip()
            if header_name:
                headers[header_name] = str(render_tool_template(value, data))

    # 4. 鉴权：bearer 写入 Authorization，api_key 写入 X-API-Key；不覆盖已显式配置的同名请求头
    auth_type = str(tool.get("authType") or tool.get("auth_type") or "none").lower()
    auth_value = str(tool.get("authValue") or tool.get("auth_value") or "")
    if auth_value:
        if auth_type == "bearer":
            headers.setdefault("Authorization", "Bearer " + auth_value)
        elif auth_type in ("api_key", "apikey"):
            headers.setdefault("X-API-Key", auth_value)

    # 5. 请求体：模板渲染后优先按 JSON 发送，解析失败按纯文本发送
    raw_body = tool.get("body") if tool.get("body") is not None else tool.get("bodyTemplate")
    if raw_body is None:
        raw_body = tool.get("body_template")
    body_json: Any = None
    body_text: str | None = None
    if isinstance(raw_body, str) and raw_body.strip():
        rendered = str(render_tool_template(raw_body, data))
        try:
            body_json = json.loads(rendered)
        except Exception:  # noqa: BLE001
            body_text = rendered
    elif isinstance(raw_body, (dict, list)) and raw_body:
        body_json = raw_body

    # 6. 超时：毫秒转秒，限制在 1~60 秒之间
    timeout_ms = tool.get("timeoutMs") or tool.get("timeout_ms") or 10000
    try:
        timeout = max(1.0, min(float(timeout_ms) / 1000.0, 60.0))
    except (TypeError, ValueError):
        timeout = 10.0

    # 7. 发起请求：GET/HEAD/DELETE 不发送请求体，其余按 JSON / 文本发送
    try:
        async with _build_client(timeout) as client:
            if method in ("GET", "HEAD", "DELETE"):
                resp = await client.request(method, url, headers=headers)
            elif body_json is not None:
                resp = await client.request(method, url, headers=headers, json=body_json)
            elif body_text is not None:
                resp = await client.request(method, url, headers=headers, content=body_text.encode("utf-8"))
            else:
                resp = await client.request(method, url, headers=headers)
    except Exception as exc:  # noqa: BLE001
        message = f"HTTP 工具「{name}」请求失败：{exc}"
        logger.warning("http tool %s request failed: %s", name, type(exc).__name__)
        return False, {"error": message, "url": url}, message

    # 8. 解析响应：截断 4000 字，优先按 JSON 返回
    text = resp.text[:4000]
    try:
        parsed = resp.json()
    except Exception:  # noqa: BLE001
        parsed = None
    result: Dict[str, Any] = {
        "status": resp.status_code,
        "url": url,
        "body": parsed if parsed is not None else text,
    }
    if 200 <= resp.status_code < 400:
        return True, result, ""
    message = f"HTTP 工具「{name}」返回状态码 {resp.status_code}"
    result["error"] = message
    return False, result, message
