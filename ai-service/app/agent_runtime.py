"""业务智能体运行时：Function Calling 工具循环 + Skills 触发注入 + MCP 工具接入。

职责：
- 提供业务智能体流式执行入口 ``run_agent_stream``，以 SSE 事件向前端输出推理与工具调用过程；
- 维护内置工具定义（``BUILTIN_TOOLS``）及平台工具配置到内置工具的映射；
- 实现 Skills 触发匹配（关键词/触发短语）与提示词、工具注入；
- 接入外部 MCP 服务：连接握手、发现工具并转为 Function Calling 工具、调用工具；
- 通过后端内部 HTTP 接口执行知识检索、本体查询、创建工单、SQL 查询等真实业务操作。

主要流程：
1. 解析请求参数（trace_id、agent_name、question、模型配置、租户等），推送 start 事件；
2. 校验 LLM 可用性与问题非空；
3. Skills 触发匹配并推送 skill 事件；
4. 映射内置工具、接入 MCP 服务并发现工具，组装 OpenAI 风格 tools schema；
5. 拼接系统提示词（基础提示词 + 工具说明 + 命中的 Skills 提示词）与历史消息；
6. 进入最多 5 轮的 Function Calling 循环：流式调用 LLM → 若有 tool_calls 则逐个执行
   （内置工具 / MCP 工具），推送 tool 事件并把工具结果作为 role=tool 消息回填 → 继续下一轮；
7. 无工具调用时结束循环，推送 end 事件（完整文本、工具调用摘要、命中 Skills）；
8. 异常时推送 error 事件，最后关闭所有 MCP 客户端。

与其他模块/后端/数据库的关系：
- 模型调用：``llm.stream_chat_step``（支持工具调用）与 ``llm.stream_chat``（降级普通对话）；
- MCP：``mcp_client.MCPClient`` / ``make_tool_function_name``；
- 后端：通过 ``settings.backend_url`` 调用知识库召回、本体查询、工单、SQL 等内部接口；
- 数据库：不直接访问数据库，SQL 查询经后端接口执行。
"""

import json
import logging
import re
import time
import uuid
from typing import Any, AsyncIterator, Dict, List, Optional, Tuple

import httpx

from . import managed_qa
from .config import settings
from .errors import (
    AIError,
    ERR_LLM_NOT_CONFIGURED,
    ERR_MODEL_CALL_FAILED,
    ERR_SANDBOX_RESTRICTED,
)
from .llm import llm_available, stream_chat_events, stream_chat_step
from .mcp_client import MCPClient, make_tool_function_name
from .tool_http import call_http_tool
from .schemas import RecallRequest
from .skill_matcher import match_skills_scored
from .sse import error_event, sse_event

logger = logging.getLogger("ai-service.agent")

# ==================== 内置工具定义 ====================

# 内置工具注册表：键为工具函数名（同时作为 Function Calling 的函数名），
# 值为包含 displayName（前端展示名）、description（给模型看的用途说明）、
# parameters（JSON Schema 参数定义）的字典。
# 包含：知识检索 kb_search、本体查询 ontology_query、创建工单 create_workorder、
# 通知发送 notify、图表生成 chart_generate、SQL 查询 sql_query。
BUILTIN_TOOLS: Dict[str, Dict[str, Any]] = {
    "kb_search": {
        "displayName": "知识检索",
        "description": "检索能源运营知识库（制度、设备手册、项目报告等），返回相关片段与来源文档。",
        "parameters": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "检索问题或关键词"},
                "top_k": {"type": "integer", "description": "返回条数，默认 5"},
                "space_ids": {
                    "type": "array",
                    "items": {"type": "integer"},
                    "description": "知识空间 ID 列表，不传则使用智能体绑定空间",
                },
            },
            "required": ["query"],
        },
    },
    "ontology_query": {
        "displayName": "本体查询",
        "description": "查询能源本体对象类型、属性、关系、规则与图谱实例；可传 SPARQL 只读查询或按对象/关键词查询。",
        "parameters": {
            "type": "object",
            "properties": {
                "object_type": {"type": "string", "description": "对象类型编码，如 Site/Device/Alarm/WorkOrder"},
                "keyword": {"type": "string", "description": "按名称/编号/属性模糊匹配"},
                "sparql": {"type": "string", "description": "只读 SPARQL 查询语句（SELECT/ASK）"},
                "limit": {"type": "integer", "description": "返回条数，默认 20"},
            },
        },
    },
    "create_workorder": {
        "displayName": "创建工单",
        "description": "在运维工单系统中创建一条工单，返回工单编号与状态。",
        "parameters": {
            "type": "object",
            "properties": {
                "title": {"type": "string", "description": "工单标题"},
                "description": {"type": "string", "description": "问题描述与处置建议"},
                "priority": {"type": "string", "description": "优先级：高/中/低"},
                "assignee": {"type": "string", "description": "处理人，如 工程师甲"},
                "source": {"type": "string", "description": "来源，默认 Agent"},
                "alarm_id": {"type": "string", "description": "关联告警编号"},
            },
            "required": ["title"],
        },
    },
    "notify": {
        "displayName": "通知发送",
        "description": "向运维人员或值班群发送站内通知（PoC 环境为受控模拟发送）。",
        "parameters": {
            "type": "object",
            "properties": {
                "target": {"type": "string", "description": "通知对象，如 运维值班/工程师甲"},
                "message": {"type": "string", "description": "通知内容"},
            },
            "required": ["message"],
        },
    },
    "chart_generate": {
        "displayName": "图表生成",
        "description": "根据结构化数据生成 ECharts 图表配置。",
        "parameters": {
            "type": "object",
            "properties": {
                "title": {"type": "string"},
                "chart_type": {"type": "string", "description": "line/bar/pie"},
                "categories": {"type": "array", "items": {"type": "string"}},
                "values": {"type": "array", "items": {"type": "number"}},
            },
            "required": ["title", "values"],
        },
    },
    "sql_query": {
        "displayName": "SQL 查询",
        "description": "对能源运营主库执行只读 SELECT 查询（仅白名单表，最多 50 行）。",
        "parameters": {
            "type": "object",
            "properties": {"query": {"type": "string", "description": "只读 SELECT 语句"}},
            "required": ["query"],
        },
    },
}


def map_builtin_tools(tool_configs: List[Dict[str, Any]]) -> List[str]:
    """将平台工具配置映射为可执行内置工具。

    平台工具配置项可能使用 name / displayName / cat 描述工具，按其文本中的
    关键词（知识/检索、本体/SPARQL/ONTOLOGY、工单、通知、图表、SQL/数据库）
    映射到对应的内置工具键，并去重保持顺序。

    参数：
        tool_configs: 平台工具配置字典列表。

    返回：
        内置工具键列表；当配置为空或均无法映射时，返回默认三件套
        ``["kb_search", "ontology_query", "create_workorder"]``。
    """
    if not tool_configs:
        # 未配置工具时提供默认的检索 + 本体查询 + 工单创建能力
        return ["kb_search", "ontology_query", "create_workorder"]
    keys: List[str] = []
    for item in tool_configs:
        # 兼容不同字段名，统一取工具展示文本用于关键词匹配
        name = str(item.get("name") or item.get("displayName") or item.get("cat") or "")
        upper = name.upper()
        mapped = None
        # 按关键词映射到内置工具键
        if "知识" in name or "检索" in name:
            mapped = "kb_search"
        elif "本体" in name or "SPARQL" in upper or "ONTOLOGY" in upper:
            mapped = "ontology_query"
        elif "工单" in name:
            mapped = "create_workorder"
        elif "通知" in name:
            mapped = "notify"
        elif "图表" in name:
            mapped = "chart_generate"
        elif "SQL" in upper or "数据库" in name:
            mapped = "sql_query"
        # 去重追加，保持配置顺序
        if mapped and mapped not in keys:
            keys.append(mapped)
    return keys or ["kb_search", "ontology_query", "create_workorder"]


def _skill_tool_keys(tools_text: str) -> List[str]:
    """根据 Skill 配置的工具文本描述推断需要启用的内置工具键。

    参数：
        tools_text: Skill 的 tools 字段文本（如“知识检索、工单”）。

    返回：
        匹配到的内置工具键列表（kb_search / ontology_query / create_workorder /
        notify / chart_generate / sql_query）。
    """
    keys: List[str] = []
    text = tools_text or ""
    if "知识" in text or "检索" in text:
        keys.append("kb_search")
    if "本体" in text or "SPARQL" in text.upper():
        keys.append("ontology_query")
    if "工单" in text:
        keys.append("create_workorder")
    if "通知" in text:
        keys.append("notify")
    if "图表" in text:
        keys.append("chart_generate")
    if "SQL" in text.upper():
        keys.append("sql_query")
    return keys


# ==================== Skills 触发匹配 ====================


def match_skills(question: str, skills: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """根据用户问题匹配可用的 Skills 列表（规则打分版）。

    匹配与打分逻辑委托给 ``skill_matcher.match_skills_scored``：
    - 文本规范化 + 分词（jieba 可选降级）；
    - trigger 支持 ``|`` 严格 OR 与引号精确短语；
    - 按「短语 / 关键词 × IDF」打分，叠加覆盖率，阈值过滤后按分数排序取 TopK；
    - 返回 score / rank / matchedBy 便于前端展示与排查。

    本函数负责补齐平台展示字段：toolKeys（推断出的内置工具键）、promptPreview、
    effect（命中效果说明），并保持原有返回字段兼容。

    参数：
        question: 用户问题。
        skills: Skills 配置列表，每项支持字段：
            id、name、trigger/triggerCond/trigger_cond、prompt、tools、enabled/on、
            priority（可选）、min_score（可选）。

    返回：
        命中 Skill 的规范化列表，每项包含 id、name、trigger、tools、prompt、
        promptPreview（前 120 字）、toolKeys、effect、score、rank、matchedBy。
    """
    matched: List[Dict[str, Any]] = []
    # 由独立匹配器完成规范化、分词、打分、排序与 TopK 收敛
    for item in match_skills_scored(question, skills or []):
        skill = item["skill"]
        # 兼容 trigger / triggerCond / trigger_cond 三种字段命名
        trigger = str(skill.get("trigger") or skill.get("triggerCond") or skill.get("trigger_cond") or "")
        name = str(skill.get("name") or "未命名 Skill")
        prompt = str(skill.get("prompt") or "")
        tools = str(skill.get("tools") or "")
        # 根据工具文本推断需要启用的内置工具
        tool_keys = _skill_tool_keys(tools)
        # 生成便于前端展示的命中效果说明
        effect = f"注入提示词（{len(prompt)} 字）"
        if tools:
            effect += f"，关联工具：{tools}"
        if tool_keys:
            effect += f"，已启用：{'、'.join(BUILTIN_TOOLS[k]['displayName'] for k in tool_keys)}"
        matched.append(
            {
                "id": skill.get("id") or 0,
                "name": name,
                "trigger": trigger,
                "tools": tools,
                "prompt": prompt,
                "promptPreview": prompt[:120],
                "toolKeys": tool_keys,
                "effect": effect,
                # 新增字段：命中分数、排名与可解释证据（旧调用方忽略即可）
                "score": item["score"],
                "rank": item["rank"],
                "matchedBy": item["matchedBy"],
            }
        )
    return matched


# ==================== 后端内部调用 ====================

async def _call_backend(
    method: str,
    path: str,
    payload: Optional[Dict[str, Any]] = None,
    tenant: str = "default",
    trace_id: str = "",
    timeout: float = 30.0,
) -> Any:
    """调用后端服务内部 HTTP 接口。

    请求头统一携带租户标识 ``X-Tenant-Id``、调用方标识 ``X-User-Id: ai-service``
    以及可选的 ``X-Trace-Id`` 链路追踪 ID。

    参数：
        method: HTTP 方法（GET/POST 等）。
        path: 接口路径（相对 backend_url，如 ``/api/internal/kb/recall``）。
        payload: JSON 请求体。
        tenant: 租户标识，默认 default。
        trace_id: 链路追踪 ID，非空时写入请求头。
        timeout: 请求超时时间（秒），默认 30 秒。

    返回：
        后端响应解包后的数据：若响应为 ``{"code": 0, "data": ...}`` 统一结构则返回 data 字段；
        非 JSON 响应返回 ``{"text": 前 2000 字符}``；其他情况返回原始响应体。

    异常：
        RuntimeError: HTTP 状态码 >= 400，或响应体 code 非 0 时抛出。
    """
    url = settings.backend_url.rstrip("/") + path
    headers = {
        "Content-Type": "application/json",
        "X-Tenant-Id": tenant or "default",
        "X-User-Id": "ai-service",
    }
    if trace_id:
        headers["X-Trace-Id"] = trace_id
    async with httpx.AsyncClient(timeout=timeout) as client:
        resp = await client.request(method, url, headers=headers, json=payload)
        if resp.status_code >= 400:
            raise RuntimeError(f"后端接口 {path} 返回 HTTP {resp.status_code}：{resp.text[:200]}")
        try:
            body = resp.json()
        except Exception:  # noqa: BLE001
            # 非 JSON 响应（如纯文本）截断后封装返回
            return {"text": resp.text[:2000]}
    # 兼容后端统一响应结构 {code, message, data}
    if isinstance(body, dict) and "code" in body:
        code = body.get("code")
        if code not in (0, None):
            raise RuntimeError(str(body.get("message") or f"后端接口 {path} 执行失败（{code}）"))
        if "data" in body:
            return body.get("data")
    return body


def _preview(value: Any, limit: int = 1200) -> str:
    """将任意对象序列化为 JSON 预览字符串并按长度截断。

    用于限制回填给模型的工具结果长度，避免上下文过长。

    参数：
        value: 待序列化对象。
        limit: 最大字符数，默认 1200。

    返回：
        JSON 字符串（中文不转义）；超长时截断并追加 ``...(已截断)``。
    """
    try:
        text = json.dumps(value, ensure_ascii=False, default=str)
    except Exception:  # noqa: BLE001
        text = str(value)
    return text if len(text) <= limit else text[:limit] + "...(已截断)"


# ==================== 内置工具执行 ====================

async def _execute_builtin(
    tool_name: str,
    args: Dict[str, Any],
    ctx: Dict[str, Any],
) -> Tuple[bool, Any, str]:
    """执行内置工具分发。

    根据工具名将调用分发到具体实现：
    - ``kb_search``：调用后端知识库召回接口 ``/api/internal/kb/recall``；
    - ``ontology_query``：提供 sparql 时调用 ``/api/graph/sparql``，否则调用
      ``/api/internal/ontology/query`` 按对象类型/关键词查询；
    - ``create_workorder``：调用后端工单工具接口 ``/api/workflow/tools/workorder`` 创建工单；
    - ``notify``：PoC 环境受控模拟发送站内通知，不真正外发；
    - ``chart_generate``：基于传入的分类与数值构造 ECharts 配置；
    - ``sql_query``：调用后端 ``/api/internal/agent/sql`` 执行只读 SQL 查询。

    参数：
        tool_name: 内置工具键名。
        args: 模型生成的工具调用参数。
        ctx: 执行上下文，包含 tenant_id、trace_id、question、space_ids、kb_top_k。

    返回：
        ``(success, result, error_msg)`` 三元组：成功时 success=True、error_msg 为空；
        失败时 success=False、error_msg 为中文错误说明。

    副作用：
        可能发起对后端内部接口的 HTTP 调用（知识召回、本体查询、创建工单、SQL 查询）。
    """
    tenant = ctx.get("tenant_id") or "default"
    trace_id = ctx.get("trace_id") or ""
    try:
        if tool_name == "kb_search":
            # 知识检索：参数未提供 query 时回退使用用户原始问题
            query = str(args.get("query") or ctx.get("question") or "")
            if not query.strip():
                return False, {"error": "检索问题不能为空"}, "检索问题不能为空"
            space_ids = args.get("space_ids")
            # 未指定空间时使用智能体绑定的知识空间
            if not isinstance(space_ids, list) or not space_ids:
                space_ids = ctx.get("space_ids") or []
            payload = {
                "query": query,
                "spaceIds": space_ids,
                "topK": int(args.get("top_k") or ctx.get("kb_top_k") or 5),
                "threshold": 0.0,
            }
            # 经后端知识库召回接口执行检索（后端负责调用 ai-service /recall 等能力）
            data = await _call_backend(
                "POST", "/api/internal/kb/recall", payload, tenant=tenant, trace_id=trace_id
            )
            hits = []
            # 兼容后端返回的字段命名，并将每条片段内容截断为 600 字
            if isinstance(data, dict):
                for h in data.get("hits") or []:
                    if not isinstance(h, dict):
                        continue
                    hits.append(
                        {
                            "docName": h.get("docName") or h.get("name") or "",
                            "spaceId": h.get("spaceId") or h.get("space_id"),
                            "score": h.get("score"),
                            "content": str(h.get("content") or h.get("snippet") or "")[:600],
                        }
                    )
            return True, {"query": query, "count": len(hits), "hits": hits}, ""

        if tool_name == "ontology_query":
            # 本体查询：优先执行只读 SPARQL；否则按对象类型/关键词查询本体元数据
            sparql = str(args.get("sparql") or "").strip()
            if sparql:
                data = await _call_backend(
                    "POST",
                    "/api/graph/sparql",
                    {"query": sparql, "tenantId": tenant},
                    tenant=tenant,
                    trace_id=trace_id,
                )
                # 兼容 rows 包裹结构与直接返回列表两种响应
                rows = (data or {}).get("rows") if isinstance(data, dict) else data
                rows = rows or []
                # 最多回传 40 行，控制工具结果体积
                return True, {"sparql": sparql, "count": len(rows), "rows": rows[:40]}, ""
            payload = {
                "objectType": args.get("object_type") or args.get("objectType") or "",
                "keyword": args.get("keyword") or args.get("query") or "",
                "limit": int(args.get("limit") or 20),
            }
            data = await _call_backend(
                "POST", "/api/internal/ontology/query", payload, tenant=tenant, trace_id=trace_id
            )
            return True, data, ""

        if tool_name == "create_workorder":
            # 创建工单：缺省标题/描述/优先级/处理人等字段提供默认值
            title = str(args.get("title") or "智能体生成工单")
            payload = {
                "title": title,
                "description": str(args.get("description") or ctx.get("question") or "")[:2000],
                "priority": str(args.get("priority") or "中"),
                "assignee": str(args.get("assignee") or "工程师甲"),
                "source": str(args.get("source") or "Agent"),
                "alarmId": str(args.get("alarm_id") or args.get("alarmId") or ""),
            }
            data = await _call_backend(
                "POST",
                "/api/workflow/tools/workorder",
                payload,
                tenant=tenant,
                trace_id=trace_id,
            )
            return True, {"workOrder": data}, ""

        if tool_name == "notify":
            # 通知发送：PoC 环境仅做受控模拟，返回已发送结果而不真正推送
            target = str(args.get("target") or "运维值班")
            message = str(args.get("message") or "")
            if not message.strip():
                return False, {"error": "通知内容不能为空"}, "通知内容不能为空"
            return (
                True,
                {
                    "sent": True,
                    "target": target,
                    "message": message[:500],
                    "channel": "站内通知（PoC 受控模拟）",
                },
                "",
            )

        if tool_name == "chart_generate":
            # 图表生成：将模型给出的分类与数值组装为 ECharts option 配置
            title = str(args.get("title") or "数据图表")
            chart_type = str(args.get("chart_type") or "bar")
            categories = args.get("categories") or []
            values = args.get("values") or []
            option = {
                "title": {"text": title},
                "tooltip": {"trigger": "axis"},
                "xAxis": {"type": "category", "data": categories},
                "yAxis": {"type": "value"},
                "series": [{"type": chart_type, "data": values}],
            }
            return True, {"chartType": chart_type, "title": title, "option": option}, ""

        if tool_name == "sql_query":
            # SQL 查询：仅透传 SELECT 语句给后端白名单校验与执行
            query = str(args.get("query") or "").strip()
            if not query:
                return False, {"error": "SQL 语句不能为空"}, "SQL 语句不能为空"
            data = await _call_backend(
                "POST", "/api/internal/agent/sql", {"query": query}, tenant=tenant, trace_id=trace_id
            )
            return True, data, ""

        # 未注册的工具名视为失败
        return False, {"error": f"未知工具：{tool_name}"}, f"未知工具：{tool_name}"
    except Exception as exc:  # noqa: BLE001
        # 工具执行异常不向上抛出，转为失败结果回填给模型
        logger.warning("builtin tool %s failed: %s", tool_name, exc)
        return False, {"error": str(exc)}, str(exc)


# ==================== 工具 Schema 组装 ====================

def _openai_tool(name: str, description: str, parameters: Dict[str, Any]) -> Dict[str, Any]:
    """将工具定义转换为 OpenAI Function Calling 的 tools schema 项。

    参数：
        name: 函数名。
        description: 给模型阅读的工具用途说明。
        parameters: JSON Schema 参数定义。

    返回：
        ``{"type": "function", "function": {"name": ..., "description": ..., "parameters": ...}}``。
    """
    return {
        "type": "function",
        "function": {"name": name, "description": description, "parameters": parameters},
    }


def _parse_arguments(raw: Any) -> Dict[str, Any]:
    """解析模型返回的工具调用参数。

    参数：
        raw: 模型输出的 arguments，通常为 JSON 字符串，也可能已是字典。

    返回：
        参数字典：
        - 已是字典则原样返回；
        - 字符串为空返回 ``{}``；
        - JSON 解析成功但非对象时包装为 ``{"value": ...}``；
        - JSON 解析失败时包装为 ``{"raw": 原始文本}``；
        - 其他类型返回 ``{}``。
    """
    if isinstance(raw, dict):
        return raw
    if isinstance(raw, str):
        text = raw.strip()
        if not text:
            return {}
        try:
            data = json.loads(text)
            return data if isinstance(data, dict) else {"value": data}
        except Exception:  # noqa: BLE001
            return {"raw": text}
    return {}


def _build_system_prompt(base: Optional[str], matched_skills: List[Dict[str, Any]], tool_names: List[str]) -> str:
    """组装智能体系统提示词。

    组成：
    1. 基础提示词（未传入时使用能源运营业务智能体默认设定）；
    2. 若存在可用工具，追加优先调用工具、禁止编造数据的约束说明；
    3. 若命中 Skills，依次注入每个 Skill 的提示词，并追加“Skill 工具约束”提示。

    参数：
        base: 请求传入的基础系统提示词（可选）。
        matched_skills: ``match_skills`` 返回的命中 Skill 列表。
        tool_names: 当前可用工具展示名列表，用于决定是否追加工具使用说明。

    返回：
        拼接后的完整系统提示词字符串。
    """
    prompt = base or (
        "你是能源运营业务智能体，基于能源本体（点位-设备-项目-客户）与知识库回答业务问题。"
        "回答需结构化、给出可执行建议，并说明依据。"
    )
    # 有工具时提示模型优先调用工具获取真实数据
    if tool_names:
        prompt += (
            "\n\n你可以调用工具获取真实业务数据与执行操作。"
            "当问题需要知识库依据、本体数据或创建工单时，请优先调用工具，不要凭空编造数据。"
        )
    # 注入命中 Skills 的提示词正文，并汇总其工具约束
    if matched_skills:
        parts = []
        for s in matched_skills:
            parts.append(f"【命中 Skill：{s['name']}】\n{s.get('prompt') or ''}")
        prompt += "\n\n" + "\n\n".join(parts)
        hints = []
        for s in matched_skills:
            if s.get("tools"):
                hints.append(f"{s['name']} → {s['tools']}")
        if hints:
            prompt += "\n\nSkill 工具约束：优先使用以下工具：" + "；".join(hints)
    return prompt


# ==================== 主运行时 ====================

async def _managed_agent(payload, question, matched, trace_id):
    """共享演示只检索核准的知识片段，不向对话模型授予工具调用权限。"""
    if len(question) > managed_qa.MAX_TEXT:
        raise AIError(ERR_MODEL_CALL_FAILED, "请输入 1 至 1000 字的问题。")
    request = RecallRequest(
        tenant_id=payload.get("tenant_id") or "default", query=question,
        space_ids=payload.get("space_ids") or [], top_k=payload.get("kb_top_k") or 5,
        threshold=0.5, managed_approved=True,
    )
    tool = {
        "id": f"kb-{uuid.uuid4().hex[:12]}", "name": "kb_search", "displayName": "知识库检索",
        "toolType": "builtin", "server": "", "status": "running",
        "arguments": {"query": question, "topK": managed_qa.search_options(request)["top_k"]},
    }
    yield sse_event("tool", tool)
    started = time.perf_counter()
    try:
        hits = await managed_qa.retrieve(request)
        tool.update(status="completed", result={"hits": [
            {"docId": h["doc_id"], "spaceId": h["space_id"], "chunkId": h["chunk_id"],
             "score": h["score"], "snippet": h["content"][:managed_qa.MAX_TEXT]}
            for h in hits
        ]})
    except Exception as exc:
        if isinstance(exc, AIError) and exc.code == ERR_SANDBOX_RESTRICTED:
            raise
        # 智能体仍可讲解一般方法，但不能把未召回的业务数据当作已知事实。
        logger.warning("managed agent retrieval unavailable (%s)", type(exc).__name__)
        tool.update(status="failed", error="知识检索暂不可用，当前仅提供一般说明。", result={"hits": []})
    elapsed = int((time.perf_counter() - started) * 1000)
    yield sse_event("tool", {**tool, "elapsed_ms": elapsed})
    evidence = "\n".join(f"[{i}] {hit['snippet']}" for i, hit in enumerate(tool["result"]["hits"], 1))
    instruction = [str(payload.get("agent_name") or "能源业务助手")[:100],
                   str(payload.get("system_prompt") or "")[:2200]]
    instruction.extend(str(skill["prompt"])[:500] for skill in matched[:3])
    context = evidence or tool.get("error") or "无匹配资料。只能给出一般说明或根据用户已提供的数据计算。"
    messages = [
        {"role": "system", "content": "\n".join(instruction)},
        *(item for item in (payload.get("history") or []) if isinstance(item, dict)),
        {"role": "user", "content": f"知识库参考资料：\n{context}\n\n当前问题：{question}"},
    ]
    full = []
    async for event in managed_qa.chat_events(messages, purpose="agent"):
        full.append(event["content"])
        yield sse_event("delta", {"content": event["content"]})
    yield sse_event("end", {
        "content": "".join(full), "reasoning": "", "model": managed_qa.MODEL, "trace_id": trace_id,
        "toolCalls": [{**tool, "elapsedMs": elapsed}],
        "skills": [{k: v for k, v in s.items() if k not in ("prompt", "toolKeys")} for s in matched],
    })


async def run_agent_stream(payload: Dict[str, Any]) -> AsyncIterator[Dict[str, str]]:
    """业务智能体流式运行入口（SSE 事件生成器）。

    完整执行链路：
    1. 解析请求参数（trace_id/agent_name/question/model/model 配置/tenant）并推送 start 事件；
    2. 校验 LLM 可用性与问题非空，否则推送 error 事件结束；
    3. 匹配 Skills，命中则推送 skill 事件；
    4. 映射内置工具并合并 Skills 推断出的工具，构造 Function Calling schema 与元数据；
    5. 逐个连接请求中配置的 MCP 服务：握手、tools/list 发现工具，转为函数工具并推送
       tool（mcp_discover）事件（成功/失败均推送）；
    6. 组装系统提示词与历史消息（最多取最近 10 条 user/assistant）；
    7. 进入最多 5 轮的 Function Calling 工具循环：
       - 流式调用模型，delta 文本作为 delta 事件推送；
       - 若模型返回 tool_calls，先推送每个工具的 running 事件，再按类型分发执行
         （内置工具或 MCP 工具），完成后推送 completed/failed 事件；
       - 将工具结果序列化截断后以 role=tool 消息回填，进入下一轮；
       - 若模型不支持 tools 参数且尚未输出内容，降级为普通流式对话；
    8. 循环结束推送 end 事件（完整文本、工具调用摘要、命中 Skills、trace_id、模型）；
    9. AIError 或其他异常时推送 error 事件；finally 中关闭所有 MCP 客户端。

    参数：
        payload: 智能体请求参数字典（对应 AgentChatRequest，另可包含由工作流传入的字段），
            支持键：trace_id、agent_name、question、model、model_config、model_configs、
            tenant_id、skills、tools、mcp_servers、system_prompt、history、space_ids、kb_top_k。

    产出：
        SSE 事件字典，事件类型包括 start / skill / tool / delta / end / error。

    副作用：
        - 连接并关闭外部 MCP 服务；
        - 内置工具可能调用后端内部 HTTP 接口（知识检索、本体查询、创建工单、SQL 查询）。
    """
    # 解析追踪 ID、智能体名称、问题与模型参数
    trace_id = payload.get("trace_id") or f"agent-{int(time.time() * 1000)}"
    agent_name = payload.get("agent_name") or "业务智能体"
    question = str(payload.get("question") or "").strip()
    model = str(payload.get("model") or "").strip() or None
    # 兼容“默认/default/auto”占位值，统一视为不指定模型（使用环境变量默认模型）
    if model in ("默认", "default", "auto"):
        model = None
    # 仅接受字典类型的模型配置，否则忽略
    model_config = payload.get("model_config") if isinstance(payload.get("model_config"), dict) else None
    model_configs = payload.get("model_configs") if isinstance(payload.get("model_configs"), dict) else None
    tenant = str(payload.get("tenant_id") or "default")
    trace_ctx = trace_id
    managed = settings.managed_qa_configured and payload.get("managed_approved") is True
    if managed:
        model = managed_qa.MODEL

    # 首个 SSE 事件：通知前端开始处理，并返回追踪 ID 与实际模型
    yield sse_event(
        "start",
        {"trace_id": trace_id, "agent": agent_name, "model": model or settings.llm_model},
    )
    # 校验模型可用性与问题非空，失败时以 error 事件结束
    if settings.sqw_public_sandbox and not managed:
        yield error_event(ERR_SANDBOX_RESTRICTED, "当前环境未启用受控智能体对话。")
        return
    if not managed and not llm_available(model, model_config, model_configs):
        yield error_event(ERR_LLM_NOT_CONFIGURED, "未配置大模型服务，智能体暂不可用")
        return
    if not question:
        yield error_event(ERR_MODEL_CALL_FAILED, "请输入问题")
        return

    # 1. Skills 触发匹配
    # 根据用户问题匹配 Skills，命中后推送 skill 事件（仅暴露摘要信息，不暴露完整提示词）
    skills = payload.get("skills") or []
    matched = match_skills(question, skills)
    if managed:
        matched = matched[:3]
        try:
            managed_qa.check_public_text(question)
            for skill in matched:
                managed_qa.check_public_text(skill["prompt"])
        except AIError as exc:
            yield error_event(exc.code, exc.message)
            return
        for skill in matched:
            skill["effect"] = "已加入业务提示，工具仅限知识库检索"
    if matched:
        yield sse_event(
            "skill",
            {
                "skills": [
                    {
                        "id": s["id"],
                        "name": s["name"],
                        "trigger": s["trigger"],
                        "tools": s["tools"],
                        "promptPreview": s["promptPreview"],
                        "effect": s["effect"],
                        # Phase 2：透传命中分数、排名与可解释证据，供前端展示与落库排查
                        "score": s.get("score"),
                        "rank": s.get("rank"),
                        "matchedBy": s.get("matchedBy") or [],
                    }
                    for s in matched
                ]
            },
        )

    if managed:
        try:
            async for event in _managed_agent(payload, question, matched, trace_id):
                yield event
        except AIError as exc:
            yield error_event(exc.code, exc.message)
        except Exception as exc:
            logger.warning("managed agent failed (%s)", type(exc).__name__)
            yield error_event(ERR_MODEL_CALL_FAILED, "智能体暂时无法完成对话，请稍后重试。")
        return

    # 2. 组装内置工具
    # 先根据平台工具配置映射内置工具，再合并命中 Skills 推断出的工具（去重）
    builtin_keys = map_builtin_tools(payload.get("tools") or [])
    for skill in matched:
        for key in skill.get("toolKeys") or []:
            if key not in builtin_keys:
                builtin_keys.append(key)
    # 构造 OpenAI Function Calling 格式的工具 schema 列表
    tools_schema: List[Dict[str, Any]] = [
        _openai_tool(key, BUILTIN_TOOLS[key]["description"], BUILTIN_TOOLS[key]["parameters"])
        for key in builtin_keys
        if key in BUILTIN_TOOLS
    ]
    # 工具元数据：函数名 → 展示名/类型（builtin 或 mcp）/所属服务，用于 SSE 事件展示
    tool_meta: Dict[str, Dict[str, Any]] = {
        key: {
            "displayName": BUILTIN_TOOLS[key]["displayName"],
            "toolType": "builtin",
            "server": "",
        }
        for key in builtin_keys
        if key in BUILTIN_TOOLS
    }

    # 2.1 注册自建 HTTP 工具（P1-01 / T10）：平台「工具与模型」中 tool_type=HTTP 的工具
    # 映射为 http_tool_<id> 函数，参数 Schema 取工具配置的 paramsSchema（缺失时给一个 input 参数兜底）。
    # 公开演示环境不允许外呼，直接跳过注册，避免模型误以为可以调用外部服务。
    http_tool_map: Dict[str, Dict[str, Any]] = {}
    if not settings.sqw_public_sandbox:
        for item in payload.get("tools") or []:
            if not isinstance(item, dict):
                continue
            if str(item.get("toolType") or item.get("tool_type") or "").upper() != "HTTP":
                continue
            tool_id = str(item.get("id") or "").strip()
            if not tool_id:
                continue
            fn_name = f"http_tool_{tool_id}"
            if fn_name in tool_meta:
                continue
            raw_schema = item.get("paramsSchema") or item.get("params_schema")
            if isinstance(raw_schema, str):
                try:
                    raw_schema = json.loads(raw_schema) if raw_schema.strip() else None
                except Exception:  # noqa: BLE001
                    raw_schema = None
            # 只接受标准的对象 Schema，其余情况回退为单参数 input，保证 Function Calling 可用
            if isinstance(raw_schema, dict) and raw_schema.get("type") == "object":
                schema = raw_schema
            else:
                schema = {
                    "type": "object",
                    "properties": {"input": {"type": "string", "description": "传给工具的输入内容"}},
                }
            desc = str(item.get("desc") or item.get("description") or item.get("name") or "自建 HTTP 工具")
            tools_schema.append(_openai_tool(fn_name, desc, schema))
            tool_meta[fn_name] = {
                "displayName": str(item.get("name") or fn_name),
                "toolType": "http",
                "server": "HTTP 工具",
            }
            http_tool_map[fn_name] = item

    # 3. 接入 MCP 服务并发现工具
    # mcp_clients 保存成功连接的客户端用于最终关闭；
    # mcp_tool_map 将清洗后的函数名映射到 (客户端, 原始工具名, 服务名)
    mcp_clients: Dict[str, MCPClient] = {}
    mcp_tool_map: Dict[str, Tuple[MCPClient, str, str]] = {}
    try:
        for server in payload.get("mcp_servers") or []:
            if not isinstance(server, dict):
                continue
            # 兼容不同字段命名，未提供 id 时随机生成短 ID
            server_id = str(server.get("id") or server.get("name") or uuid.uuid4().hex[:6])
            server_name = str(server.get("name") or f"MCP-{server_id}")
            transport = str(server.get("transport") or server.get("trans") or "SSE")
            endpoint = str(server.get("endpoint") or "")
            auth_type = str(server.get("auth_type") or server.get("auth") or "")
            secret = str(server.get("secret") or "")
            started = time.perf_counter()
            client = MCPClient(
                name=server_name,
                transport=transport,
                endpoint=endpoint,
                auth_type=auth_type,
                secret=secret,
                timeout=6.0,
            )
            discover_call_id = f"mcp_discover_{server_id}_{int(time.time() * 1000)}"
            try:
                # 建立连接（initialize 握手）并拉取工具清单
                await client.connect()
                discovered = await client.list_tools()
                elapsed = int((time.perf_counter() - started) * 1000)
                mcp_clients[server_id] = client
                names: List[str] = []
                for tool in discovered:
                    original = tool["name"]
                    # 生成全局唯一的函数名，避免不同服务/工具重名
                    fn_name = make_tool_function_name(server_id, original)
                    if fn_name in tool_meta:
                        fn_name = fn_name[:50] + "_" + uuid.uuid4().hex[:4]
                    schema = tool.get("inputSchema") or {"type": "object", "properties": {}}
                    desc = tool.get("description") or f"MCP 工具 {original}（来自 {server_name}）"
                    tools_schema.append(_openai_tool(fn_name, desc, schema))
                    tool_meta[fn_name] = {
                        "displayName": f"{server_name} · {original}",
                        "toolType": "mcp",
                        "server": server_name,
                        "originalName": original,
                    }
                    mcp_tool_map[fn_name] = (client, original, server_name)
                    names.append(original)
                # 推送工具发现成功事件，前端可展示发现的 MCP 工具列表
                yield sse_event(
                    "tool",
                    {
                        "id": discover_call_id,
                        "name": "mcp_discover",
                        "displayName": f"MCP 工具发现 · {server_name}",
                        "toolType": "mcp",
                        "server": server_name,
                        "status": "completed",
                        "arguments": {"transport": transport, "endpoint": endpoint},
                        "result": {
                            "server": server_name,
                            "protocol": client.protocol_version,
                            "tools": names,
                            "count": len(names),
                        },
                        "elapsed_ms": elapsed,
                    },
                )
            except Exception as exc:  # noqa: BLE001
                # MCP 连接/发现失败不影响主流程，关闭客户端并推送失败事件
                await client.close()
                elapsed = int((time.perf_counter() - started) * 1000)
                logger.info("MCP server %s discover failed: %s", server_name, exc)
                yield sse_event(
                    "tool",
                    {
                        "id": discover_call_id,
                        "name": "mcp_discover",
                        "displayName": f"MCP 工具发现 · {server_name}",
                        "toolType": "mcp",
                        "server": server_name,
                        "status": "failed",
                        "arguments": {"transport": transport, "endpoint": endpoint},
                        "error": str(exc),
                        "result": {"error": str(exc)},
                        "elapsed_ms": elapsed,
                    },
                )

        # 4. 组装消息与系统提示词
        # 系统提示词由基础提示词 + 工具说明 + 命中 Skills 提示词组成
        tool_display_names = [m["displayName"] for m in tool_meta.values()]
        system_prompt = _build_system_prompt(payload.get("system_prompt"), matched, tool_display_names)
        messages: List[Dict[str, Any]] = [{"role": "system", "content": system_prompt}]
        # 历史消息仅保留最近 10 条且角色为 user/assistant 的非空消息
        history = payload.get("history") or []
        for item in history[-10:]:
            if not isinstance(item, dict):
                continue
            role = item.get("role")
            content = item.get("content")
            if role in ("user", "assistant") and content:
                messages.append({"role": role, "content": str(content)})
        # 追加当前用户问题
        messages.append({"role": "user", "content": question})

        # 工具执行上下文：供内置工具获取租户、追踪 ID、原始问题、知识空间与 top_k
        tool_ctx = {
            "tenant_id": tenant,
            "trace_id": trace_ctx,
            "question": question,
            "space_ids": payload.get("space_ids") or [],
            "kb_top_k": payload.get("kb_top_k") or 5,
        }

        # 累计本轮对话产生的完整文本、思考过程与工具调用摘要，用于最终 end 事件
        full_text: List[str] = []
        full_reasoning: List[str] = []
        tool_summary: List[Dict[str, Any]] = []
        # 命中 Skills 的对外公开字段（不包含完整 prompt）
        skills_public = [
            {
                "id": s["id"],
                "name": s["name"],
                "trigger": s["trigger"],
                "tools": s["tools"],
                "promptPreview": s["promptPreview"],
                "effect": s["effect"],
            }
            for s in matched
        ]

        # Function Calling 工具循环：最多进行 5 轮，防止模型无限调用工具
        max_iterations = 5
        for _ in range(max_iterations):
            assistant_text: List[str] = []
            tool_calls: List[Dict[str, Any]] = []
            emitted = False
            try:
                # 流式调用模型（携带工具 schema），边收文本边推送 delta 事件
                async for ev in stream_chat_step(
                    messages,
                    tools=tools_schema if tools_schema else None,
                    model=model,
                    model_config=model_config,
                    model_configs=model_configs,
                ):
                    if ev.get("type") == "delta":
                        emitted = True
                        delta = ev.get("content") or ""
                        assistant_text.append(delta)
                        full_text.append(delta)
                        yield sse_event("delta", {"content": delta})
                    elif ev.get("type") == "reasoning":
                        # 模型思考过程增量：累积并通过 reasoning 事件实时推送给前端
                        reasoning_delta = ev.get("content") or ""
                        if reasoning_delta:
                            emitted = True
                            full_reasoning.append(reasoning_delta)
                            yield sse_event("reasoning", {"content": reasoning_delta})
                    elif ev.get("type") == "tool_calls":
                        # 流结束后模型给出的工具调用列表
                        tool_calls = ev.get("tool_calls") or []
            except AIError as exc:
                # 部分 OpenAI 兼容模型不支持 tools 参数：未输出内容时降级为普通流式对话
                if tools_schema and not emitted:
                    logger.warning("tool calling unsupported or failed, fallback plain chat: %s", exc)
                    # 清空工具 schema，后续轮次不再传 tools 参数
                    tools_schema = []
                    async for plain_ev in stream_chat_events(
                        messages,
                        model=model,
                        model_config=model_config,
                        model_configs=model_configs,
                    ):
                        if plain_ev.get("type") == "reasoning":
                            # 降级普通对话时同样透传思考过程
                            reasoning_delta = plain_ev.get("content") or ""
                            if reasoning_delta:
                                emitted = True
                                full_reasoning.append(reasoning_delta)
                                yield sse_event("reasoning", {"content": reasoning_delta})
                            continue
                        emitted = True
                        delta = plain_ev.get("content") or ""
                        assistant_text.append(delta)
                        full_text.append(delta)
                        yield sse_event("delta", {"content": delta})
                    tool_calls = []
                else:
                    # 已输出部分内容或本身无工具时，错误直接向上抛出由外层推送 error 事件
                    raise

            # 模型本轮没有发起工具调用，说明已得到最终回答，结束循环
            if not tool_calls:
                break

            # 将模型本轮的 assistant 消息（含 tool_calls）追加到上下文，供后续工具结果关联
            assistant_content = "".join(assistant_text)
            assistant_msg: Dict[str, Any] = {
                "role": "assistant",
                "content": assistant_content or None,
                "tool_calls": [
                    {
                        "id": tc.get("id"),
                        "type": "function",
                        "function": {
                            "name": tc["function"]["name"],
                            "arguments": tc["function"].get("arguments") or "{}",
                        },
                    }
                    for tc in tool_calls
                ],
            }
            messages.append(assistant_msg)

            # 逐个执行模型请求的工具调用
            for tc in tool_calls:
                call_id = str(tc.get("id") or f"call_{uuid.uuid4().hex[:8]}")
                fn_name = str((tc.get("function") or {}).get("name") or "")
                args = _parse_arguments((tc.get("function") or {}).get("arguments"))
                meta = tool_meta.get(fn_name, {"displayName": fn_name, "toolType": "builtin", "server": ""})
                # 推送工具开始执行事件（status=running）
                yield sse_event(
                    "tool",
                    {
                        "id": call_id,
                        "name": fn_name,
                        "displayName": meta["displayName"],
                        "toolType": meta["toolType"],
                        "server": meta.get("server") or "",
                        "status": "running",
                        "arguments": args,
                    },
                )
                started = time.perf_counter()
                success = False
                result: Any = None
                error_msg = ""
                # 按工具来源分发：内置工具直接执行；MCP 工具通过对应客户端调用；未知工具报错
                if fn_name in BUILTIN_TOOLS:
                    success, result, error_msg = await _execute_builtin(fn_name, args, tool_ctx)
                elif fn_name in http_tool_map:
                    # 自建 HTTP 工具：按工具配置发起真实请求，失败信息回传给模型与事件流
                    success, result, error_msg = await call_http_tool(http_tool_map[fn_name], args, tool_ctx)
                elif fn_name in mcp_tool_map:
                    client, original_name, server_name = mcp_tool_map[fn_name]
                    try:
                        # 使用原始工具名调用 MCP tools/call
                        mcp_result = await client.call_tool(original_name, args)
                        result = {
                            "server": server_name,
                            "tool": original_name,
                            "text": mcp_result.get("text"),
                            "structuredContent": mcp_result.get("structuredContent"),
                        }
                        # MCP 返回 isError=True 视为失败，否则成功
                        if mcp_result.get("isError"):
                            success = False
                            error_msg = str(mcp_result.get("text") or "MCP 工具返回错误")
                        else:
                            success = True
                    except Exception as exc:  # noqa: BLE001
                        success = False
                        error_msg = str(exc)
                        result = {"error": error_msg}
                else:
                    error_msg = f"未知工具：{fn_name}"
                    result = {"error": error_msg}
                elapsed = int((time.perf_counter() - started) * 1000)
                # 推送工具执行结束事件（completed / failed），包含参数、结果与耗时
                event_data: Dict[str, Any] = {
                    "id": call_id,
                    "name": fn_name,
                    "displayName": meta["displayName"],
                    "toolType": meta["toolType"],
                    "server": meta.get("server") or "",
                    "status": "completed" if success else "failed",
                    "arguments": args,
                    "result": result,
                    "elapsed_ms": elapsed,
                }
                if not success:
                    event_data["error"] = error_msg or "工具执行失败"
                yield sse_event("tool", event_data)
                # 记录到工具调用摘要（字段使用驼峰 elapsedMs，供 end 事件返回前端）
                tool_summary.append(
                    {
                        "id": call_id,
                        "name": fn_name,
                        "displayName": meta["displayName"],
                        "toolType": meta["toolType"],
                        "server": meta.get("server") or "",
                        "status": "completed" if success else "failed",
                        "arguments": args,
                        "result": result,
                        "elapsedMs": elapsed,
                        "error": error_msg if not success else "",
                    }
                )
                # 将工具结果序列化后作为 role=tool 消息回填；成功最多 6000 字，失败最多 2000 字
                tool_content = (
                    _preview(result, 6000)
                    if success
                    else _preview({"error": error_msg, "detail": result}, 2000)
                )
                messages.append({"role": "tool", "tool_call_id": call_id, "content": tool_content})

        # 循环结束：推送 end 事件，汇总完整回答、工具调用摘要、命中 Skills 与模型信息
        yield sse_event(
            "end",
            {
                "content": "".join(full_text),
                "reasoning": "".join(full_reasoning),
                "toolCalls": tool_summary,
                "skills": skills_public,
                "trace_id": trace_id,
                "model": model or settings.llm_model,
            },
        )
    except AIError as exc:
        # 业务异常：携带业务错误码推送 error 事件
        yield error_event(exc.code, exc.message)
    except Exception as exc:  # noqa: BLE001
        # 未预期异常：记录堆栈并以 60003 错误码推送 error 事件
        logger.exception("agent runtime failed")
        yield error_event(ERR_MODEL_CALL_FAILED, f"智能体调用失败：{exc}")
    finally:
        # 无论成功失败都关闭已连接的 MCP 客户端，释放连接/子进程
        for client in mcp_clients.values():
            try:
                await client.close()
            except Exception:  # noqa: BLE001
                pass
