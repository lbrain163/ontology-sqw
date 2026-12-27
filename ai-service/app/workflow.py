"""工作流引擎模块：基于 LangGraph 的节点编排、条件分支、重试、超时、人工审核中断恢复与 SSE 推送。

职责：
- 定义工作流状态结构 ``WFState`` 与执行器 ``WorkflowRunner``；
- 支持多种节点类型：start/end、llm/agent/chatflow、agent_auto/tool_agent/autonomous/auto_agent、
  skill(s)、kb/knowledge/retrieval、ontology/sparql、tool、condition/branch、human/approval/review、
  http、code/db/database；
- 支持节点级重试（retry/retryCount）、错误路由（onErrorTarget/errorTarget）、
  条件分支路由、人工审核中断（LangGraph interrupt + MemorySaver 检查点）与恢复（Command(resume=...)）；
- 以异步队列桥接后台执行任务与 SSE 输出，统一推送 start / delta / tool / end / error 事件；
- 支持整体执行超时（timeout_sec）。

主要流程：
1. ``workflow_stream`` 创建事件队列与 ``WorkflowRunner``，后台任务调用 ``runner.execute``；
2. ``execute`` 首次运行：预处理输入与 Skills 匹配（注入 skill_prompt/matched_skills），
   构造初始 ``WFState`` 并调用 LangGraph 图；恢复运行：使用 ``Command(resume=decision)``
   按 thread_id 从检查点继续；
3. 图执行时每个节点经 ``_wrap_node`` 包装：推送 node_start/node_end 事件、统计耗时、
   执行重试、处理错误路由或人工审核中断；
4. 若结果含 ``__interrupt__`` 则输出 status=pending_approval 的 end 事件，
   否则输出 status=completed 的 end 事件；异常时输出 error 事件。

与其他模块/后端/数据库的关系：
- 模型：``llm.stream_chat``、``llm.embed_texts``、``llm.embedding_available``；
- 智能体：自动智能体节点委托 ``agent_runtime.run_agent_stream``，Skills 匹配使用 ``match_skills``；
- 向量库：kb 节点与 kb_search 工具直接调用 ``vector_store.search`` 访问 pgvector；
- MCP：MCP 工具节点使用 ``mcp_client.MCPClient``；
- 后端：ontology 节点/工具与创建工单调用后端内部接口（``/api/graph/sparql``、``/api/workflow/tools/workorder``）。
"""

import asyncio
import json
import logging
import re
import time
import uuid
from typing import Any, AsyncIterator, Dict, List, Optional, Tuple, TypedDict

import httpx
from sse_starlette.sse import EventSourceResponse

from .config import settings
from .errors import (
    AIError,
    ERR_EMBEDDING_NOT_CONFIGURED,
    ERR_LLM_NOT_CONFIGURED,
    ERR_MODEL_CALL_FAILED,
    ERR_SANDBOX_RESTRICTED,
    ERR_WORKFLOW_FAILED,
)
from .llm import embed_texts, embedding_available, stream_chat_events
from .sse import error_event, sse_event
from .agent_runtime import match_skills, run_agent_stream
from .mcp_client import MCPClient
from .tool_http import call_http_tool
from . import managed_qa, vector_store
from .schemas import RecallRequest
from .related import QuestionGraph

logger = logging.getLogger("ai-service.workflow")

# 延迟/容错导入 LangGraph：依赖缺失时不阻断模块加载，
# 而是提供占位值，在实际执行工作流或触发人工审核时抛出明确的 60005 错误。
try:
    from langgraph.graph import END, START, StateGraph
    from langgraph.checkpoint.memory import MemorySaver
    from langgraph.types import Command, interrupt
    try:
        from langgraph.errors import GraphInterrupt
    except Exception:  # noqa: BLE001
        GraphInterrupt = None  # type: ignore
except Exception as exc:  # pragma: no cover - 依赖缺失时在调用期给出明确错误
    logger.warning("LangGraph import failed: %s", exc)
    StateGraph = None  # type: ignore
    START = "__start__"  # type: ignore
    END = "__end__"  # type: ignore
    MemorySaver = None  # type: ignore
    Command = None  # type: ignore
    GraphInterrupt = None  # type: ignore

    def interrupt(value: Any) -> Any:  # type: ignore
        """LangGraph 缺失时的 interrupt 占位实现：直接抛出工作流失败错误。

        参数：
            value: 原本要挂起并返回给审核方的信息。

        异常：
            AIError: 错误码 ERR_WORKFLOW_FAILED（60005）。
        """
        raise AIError(ERR_WORKFLOW_FAILED, "LangGraph 未正确安装，无法执行人工审核挂起")


class WFState(TypedDict, total=False):
    """工作流图状态（LangGraph State）。

    字段（total=False 表示均可缺省）：
        inputs: 工作流输入变量（含 question、model、skills、mcp_servers 等）。
        variables: 运行时变量表：既保存各节点输出（按节点 ID 键），也保存节点输出展开的顶层键
            以及 skill_prompt / matched_skills 等注入变量。
        context: RAG/知识检索上下文列表（kb 节点命中会追加）。
        output: 最终输出（end 节点写入 result/content）。
        node_runs: 节点执行记录列表（状态、耗时、输入/输出计数、错误信息）。
        branch_target: 条件分支节点计算出的目标节点 ID，供路由函数读取。
        error_routes: 错误路由映射：失败节点 ID → 错误处理目标节点 ID。
    """

    inputs: Dict[str, Any]
    variables: Dict[str, Any]
    context: List[Dict[str, Any]]
    output: Dict[str, Any]
    node_runs: List[Dict[str, Any]]
    branch_target: str
    error_routes: Dict[str, str]


# 全局内存检查点存储器：用于保存人工审核挂起时的图状态，按 thread_id 恢复。
# LangGraph 不可用时为 None，在构建图时抛出 60005。
_CHECKPOINTER = MemorySaver() if MemorySaver is not None else None


# 共享沙箱的模板只能使用公开业务数据。尤其是默认的 {{input}}，不应序列化连接配置、
# 工具定义、全部 Skills 或未筛选的会话历史。显式变量引用与整对象渲染使用同一份投影。
_PRIVATE_PROMPT_FIELDS = {
    "managedapproved", "tenantid", "model", "modelconfig", "modelconfigs", "embeddingconfig",
    "tools", "mcpservers", "skills", "history", "systemprompt", "metadata", "definition",
    "headers", "authorization", "auth", "credentials", "key", "apikey", "token", "accesstoken",
    "password", "secret", "secretkey", "connection", "conn", "endpoint", "baseurl",
}


def _prompt_values(value: Any) -> Any:
    if isinstance(value, dict):
        return {
            k: _prompt_values(v) for k, v in value.items()
            if re.sub(r"[-_]", "", str(k).lower()) not in _PRIVATE_PROMPT_FIELDS
        }
    if isinstance(value, list):
        return [_prompt_values(v) for v in value]
    return value


def _count_records(value: Any) -> int:
    """估算节点输出包含的记录条数，用于节点执行记录中的 output_count。

    规则：
    - None → 0；
    - list → 长度；
    - dict：优先取 hits/rows/items/citations/records 中列表字段的长度，
      否则非空字典计为 1，空字典计为 0；
    - 其他类型计为 1。
    """
    if value is None:
        return 0
    if isinstance(value, list):
        return len(value)
    if isinstance(value, dict):
        for key in ("hits", "rows", "items", "citations", "records"):
            if key in value and isinstance(value[key], list):
                return len(value[key])
        return 1 if value else 0
    return 1


def _render_template(template: Any, ctx: Dict[str, Any]) -> str:
    """渲染模板字符串中的 ``{{变量}}`` 占位符。

    占位符语法：``{{ key }}``，支持通过点号访问嵌套字典（由 ``_lookup`` 解析）。
    解析不到的变量渲染为空字符串；字典/列表类型的值渲染为 JSON 字符串（中文不转义）。

    参数：
        template: 模板内容（任意类型，None 视为空字符串）。
        ctx: 变量上下文。

    返回：
        渲染后的字符串。
    """
    if template is None:
        return ""
    text = str(template)

    def repl(match: re.Match) -> str:
        """单个占位符替换回调：查找变量并转为字符串。"""
        key = match.group(1).strip()
        value = _lookup(ctx, key)
        if value is None:
            return ""
        if isinstance(value, (dict, list)):
            return json.dumps(value, ensure_ascii=False)
        return str(value)

    return re.sub(r"\{\{\s*([^}]+?)\s*\}\}", repl, text)


def _lookup(ctx: Dict[str, Any], key: str) -> Any:
    """从上下文中按键查找变量值。

    先尝试直接以整个 key 作为顶层键查找；否则按 ``.`` 分割逐层深入字典取值。
    路径中任一层缺失或当前值不是字典时返回 None。

    参数：
        ctx: 变量上下文字典。
        key: 变量键或点号路径（如 ``alarm.severity``）。

    返回：
        找到的值，未找到返回 None。
    """
    if not key:
        return None
    if key in ctx:
        return ctx[key]
    current: Any = ctx
    for part in key.split("."):
        if isinstance(current, dict) and part in current:
            current = current[part]
        else:
            return None
    return current


def _to_number(value: Any) -> Optional[float]:
    """将值安全转换为浮点数；布尔值转换为 1.0/0.0，无法转换时返回 None。"""
    try:
        if isinstance(value, bool):
            return 1.0 if value else 0.0
        return float(value)
    except Exception:  # noqa: BLE001
        return None


def evaluate_condition(cond: Any, ctx: Dict[str, Any]) -> bool:
    """安全解析简单条件表达式，支持 field op value 与 in 列表。

    支持的输入形式：
    1. 字典：``{"field": "变量路径", "operator": "==", "value": 期望值}``，
       operator 缺省为 ``==``；
    2. 字符串列表成员：``severity in [高, 严重]``（逗号支持中英文，值可带引号），
       忽略大小写比较；
    3. 字符串比较：``field >= value`` / ``==`` / ``!=`` / ``>`` / ``<`` / ``<=`` / ``contains``，
       比较值可带单/双引号；
    4. 布尔字段：仅填写变量名，按布尔真值判断（None 为 False，数值非 0 为 True，
       字符串非空且不为 false/0/no/否 为 True）。

    参数：
        cond: 条件定义（字典或字符串）。
        ctx: 变量上下文，用于解析字段值。

    返回：
        条件是否成立；空条件返回 False。
    """
    if isinstance(cond, dict):
        # 字典形式条件：field/operator/value
        field = str(cond.get("field") or "")
        operator = str(cond.get("operator") or "==").lower()
        expected = cond.get("value")
        actual = _lookup(ctx, field)
        return _compare(actual, operator, expected)
    text = str(cond or "").strip()
    if not text:
        return False
    # severity in [高, 严重]
    m = re.match(r"^([\w.\u4e00-\u9fa5]+)\s+in\s+\[(.*)\]$", text, re.IGNORECASE)
    if m:
        actual = _lookup(ctx, m.group(1))
        # 拆分列表项并去除引号与空白
        options = [x.strip().strip("'\"") for x in re.split(r"[,，]", m.group(2)) if x.strip()]
        # 精确匹配或忽略大小写匹配
        return str(actual) in options or (actual is not None and str(actual).lower() in [o.lower() for o in options])
    # field op value 形式（运算符优先级按正则顺序匹配）
    m = re.match(r"^([\w.\u4e00-\u9fa5]+)\s*(>=|<=|==|!=|>|<|contains)\s*(.+)$", text, re.IGNORECASE)
    if m:
        actual = _lookup(ctx, m.group(1))
        return _compare(actual, m.group(2).lower(), m.group(3).strip().strip("'\""))
    # 布尔字段
    actual = _lookup(ctx, text)
    if isinstance(actual, bool):
        return actual
    if actual is None:
        return False
    if isinstance(actual, (int, float)):
        return actual != 0
    return str(actual).lower() not in ("", "false", "0", "no", "否")


def _compare(actual: Any, operator: str, expected: Any) -> bool:
    """按运算符比较实际值与期望值。

    规则：
    - ``contains``：actual 为列表/元组/集合时判断成员包含；否则按字符串子串包含；
    - ``==`` / ``=`` 与 ``!=`` / ``<>``：转为字符串后比较；
    - ``>`` / ``>=`` / ``<`` / ``<=``：两侧均可转为数值时做数值比较，否则返回 False。

    参数：
        actual: 实际值。
        operator: 小写运算符字符串。
        expected: 期望值。

    返回：
        比较结果布尔值。
    """
    if operator == "contains":
        if isinstance(actual, (list, tuple, set)):
            return expected in actual
        return str(expected) in str(actual or "")
    if operator in ("==", "="):
        return str(actual) == str(expected)
    if operator in ("!=", "<>"):
        return str(actual) != str(expected)
    # 数值比较：无法转换时视为不成立
    a_num = _to_number(actual)
    e_num = _to_number(expected)
    if a_num is not None and e_num is not None:
        if operator == ">":
            return a_num > e_num
        if operator == ">=":
            return a_num >= e_num
        if operator == "<":
            return a_num < e_num
        if operator == "<=":
            return a_num <= e_num
    return False


class WorkflowRunner:
    """工作流执行器：负责节点执行、图构建、错误处理与 SSE 事件发射。

    实例持有工作流定义（nodes/edges）、节点索引映射以及事件发射回调 ``emit(event, data)``。
    主要方法：
    - ``_execute_node``：按节点类型执行具体逻辑并返回 (输出, 状态增量)；
    - ``_execute_tool``：执行 tool 节点的内置/MCP/自定义工具；
    - ``_wrap_node``：包装节点执行（重试、耗时、事件、错误路由、人工审核中断透传）；
    - ``_build_graph``：将节点与连线编译为 LangGraph 图（含条件与错误路由）；
    - ``execute``：首次运行或从人工审核检查点恢复运行。
    """

    def __init__(self, definition: Dict[str, Any], emit, *, managed_approved: bool = False, tenant_id: str = "",
                 caller: Optional[Dict[str, str]] = None):
        """初始化工作流执行器。

        参数：
            definition: 工作流定义字典，包含 ``nodes``（节点列表）与 ``edges``（连线列表）。
            emit: 异步事件回调 ``async def emit(event: str, data: Dict[str, Any])``，
                用于向 SSE 队列推送事件。
        """
        self.definition = definition or {}
        self.nodes: List[Dict[str, Any]] = list(self.definition.get("nodes") or [])
        self.edges: List[Dict[str, Any]] = list(self.definition.get("edges") or [])
        # 节点 ID → 节点定义 的索引映射
        self.node_map = {str(n.get("id")): n for n in self.nodes if n.get("id") is not None}
        self.emit = emit
        # 授权只在本次执行器上生效。恢复时重新检查 Java 顶层参数，不读取检查点中的授权。
        self.tenant_id = tenant_id.strip()
        self.caller = caller or {}
        self.managed = settings.managed_qa_configured and managed_approved is True and bool(self.tenant_id)

    def _tenant(self, inputs: Dict[str, Any]) -> str:
        if settings.sqw_public_sandbox:
            return self.tenant_id or "default"
        return str(inputs.get("tenantId") or inputs.get("tenant_id") or "default")

    async def _search_knowledge(
        self, query: str, inputs: Dict[str, Any], space_ids: Optional[List[int]], top_k: int, threshold: float,
    ) -> List[Dict[str, Any]]:
        """知识节点和内置知识检索工具共用检索路径，受控查询只访问已核准的索引。"""
        if self.managed:
            return await managed_qa.retrieve(RecallRequest(
                query=query, tenant_id=self.tenant_id, space_ids=space_ids, top_k=top_k,
                threshold=threshold, managed_approved=True,
            ))
        if not embedding_available(inputs.get("embedding_config")):
            raise AIError(ERR_EMBEDDING_NOT_CONFIGURED, "未配置 Embedding 服务，知识检索无法执行")
        vectors = await embed_texts([query], embedding_config=inputs.get("embedding_config"))
        return vector_store.search(
            tenant_id=self._tenant(inputs), query_embedding=vectors[0],
            space_ids=space_ids, top_k=top_k, threshold=threshold,
        )

    async def _call_backend(self, method: str, path: str, **kwargs: Any) -> Any:
        """调用后端服务 HTTP 接口（工作流节点内部使用）。

        参数：
            method: HTTP 方法。
            path: 接口路径（相对 settings.backend_url）。
            **kwargs: 透传给 httpx 的参数，支持 headers、json、params 等；
                headers 会补充默认的 Content-Type: application/json。

        返回：
            后端统一响应结构 ``{"code": 0, "message": "...", "data": ...}`` 解包后的 data 字段；
            非统一结构返回原始 JSON 响应体；非 JSON 响应返回 ``{"text": 响应文本}``。

        异常：
            httpx.HTTPStatusError: HTTP 状态码 >= 400 时由 raise_for_status 抛出。
            AIError: 后端返回统一响应且 code 非 0 时抛出，携带后端 message。
        """
        url = settings.backend_url.rstrip("/") + path
        headers = kwargs.pop("headers", {}) or {}
        headers.setdefault("Content-Type", "application/json")
        async with httpx.AsyncClient(timeout=20) as client:
            resp = await client.request(method, url, headers=headers, **kwargs)
            resp.raise_for_status()
            try:
                body = resp.json()
            except Exception:  # noqa: BLE001
                return {"text": resp.text}
        # 兼容后端统一响应结构 {code, message, data}：
        # 工作流本体节点/工具直接读取 data 内的 objectTypes / nodes / rows，
        # 若不解包会把业务数据全部当成空结果（例如本体节点始终输出 0 条）。
        if isinstance(body, dict) and "code" in body:
            code = body.get("code")
            if code not in (0, None):
                raise AIError(
                    ERR_WORKFLOW_FAILED,
                    f"后端接口 {path} 返回错误：{body.get('message') or code}",
                )
            if "data" in body:
                return body.get("data")
        return body

    def _ancestor_ids(self, node_id: str) -> List[str]:
        """返回指定节点的全部上游祖先节点 ID（按拓扑序排列，越靠近开始节点越靠前）。

        用于 LLM 节点自动装配上下文时，只收集当前节点真正依赖的上游节点输出，
        避免把无关分支的知识库/本体结果串进提示词。

        参数：
            node_id: 目标节点 ID。

        返回：
            祖先节点 ID 列表（不含 node_id 自身），按拓扑序排列。
        """
        incoming: Dict[str, List[str]] = {}
        for edge in self.edges:
            src = str(edge.get("source") or "")
            tgt = str(edge.get("target") or "")
            if src in self.node_map and tgt in self.node_map:
                incoming.setdefault(tgt, []).append(src)
        # 反向 BFS 收集全部祖先
        visited = set()
        stack = [node_id]
        while stack:
            cur = stack.pop()
            for parent in incoming.get(cur, []):
                if parent not in visited:
                    visited.add(parent)
                    stack.append(parent)
        if not visited:
            return []
        # 对祖先子图做 Kahn 拓扑排序，保证输出按上游到下游顺序合并
        order_index = {str(n.get("id")): i for i, n in enumerate(self.nodes)}
        indeg = {nid: 0 for nid in visited}
        children: Dict[str, List[str]] = {nid: [] for nid in visited}
        for edge in self.edges:
            src = str(edge.get("source") or "")
            tgt = str(edge.get("target") or "")
            if src in visited and tgt in visited:
                children[src].append(tgt)
                indeg[tgt] += 1
        queue = sorted([nid for nid in visited if indeg[nid] == 0], key=lambda x: order_index.get(x, 0))
        ordered: List[str] = []
        while queue:
            cur = queue.pop(0)
            ordered.append(cur)
            for child in children.get(cur, []):
                indeg[child] -= 1
                if indeg[child] == 0:
                    queue.append(child)
                    queue.sort(key=lambda x: order_index.get(x, 0))
        # 存在环时兜底追加未排序节点
        for nid in visited:
            if nid not in ordered:
                ordered.append(nid)
        return ordered

    @staticmethod
    def _format_ontology_block(out: Dict[str, Any]) -> Tuple[str, int]:
        """把本体节点输出转成紧凑文本块，供 LLM 提示词引用。

        参数：
            out: 本体节点输出字典（objectTypes / nodes）。

        返回：
            (文本, 命中条数)，文本最多列出 5 个对象类型与 5 个实例；
            当节点使用 SPARQL 模式（仅有 rows 三元组）时，最多列出 10 条三元组。
        """
        lines: List[str] = []
        count = 0
        if out.get("mode") == "related":
            return "\n".join([out["answer"], *out["evidence"]]), out["count"]
        object_types = out.get("objectTypes") if isinstance(out, dict) else []
        nodes = out.get("nodes") if isinstance(out, dict) else []
        edges = out.get("edges") if isinstance(out, dict) else []
        # 对象类型元数据：最多展示 8 个对象，含属性、关系与规则，便于模型理解自建本体结构
        for obj in (object_types or [])[:8]:
            if not isinstance(obj, dict):
                continue
            name = obj.get("name") or obj.get("code") or ""
            code = obj.get("code") or ""
            parts = [f"对象：{name}（{code}）"]
            attrs = obj.get("attributes") or []
            attr_names = [str(a.get("name") or a.get("attr_key") or "") for a in attrs if isinstance(a, dict)]
            if attr_names:
                parts.append("属性：" + "、".join(attr_names[:8]))
            rels = obj.get("relations") or []
            rel_parts = [
                f"{r.get('subject_type', '')}→{r.get('object_type', '')}（{r.get('name') or r.get('relation_key') or ''}）"
                for r in rels[:6]
                if isinstance(r, dict)
            ]
            if rel_parts:
                parts.append("关系：" + "；".join(rel_parts))
            rules = obj.get("rules") or []
            rule_names = [str(x.get("name") or x.get("expression") or "") for x in rules[:3] if isinstance(x, dict)]
            if rule_names:
                parts.append("规则：" + "；".join(rule_names))
            lines.append("；".join(parts))
            count += 1
        # 勾选对象类型后的全量实例统计：即使实例列表只注入前若干条明细，模型仍能准确回答“一共多少个”
        scope_counts = out.get("scopeCounts") if isinstance(out, dict) else []
        count_parts: List[str] = []
        for item in (scope_counts or [])[:8]:
            if not isinstance(item, dict):
                continue
            name = item.get("name") or item.get("code") or ""
            code = item.get("code") or ""
            count_parts.append(f"{name}（{code}）：{item.get('count', 0)} 个")
        if count_parts:
            lines.append("对象实例统计：" + "；".join(count_parts))
            count += 1
            # 统计口径说明：问句里的泛称（例如“设备”“站点”）往往同时对应同名的单一类型和名称包含该词的其它类型
            # （例如“设备”还包含“备电设备”“能源管家设备”）。只统计同名的单一类型会少算整体数量，
            # 因此显式要求模型合并后给出合计并列出各类型明细，避免出现“只有 10 个设备”这类口径偏差。
            lines.append(
                "统计口径：问句中的泛称（如“设备”“站点”）需合并所有名称包含该词的已勾选对象类型后给出合计，"
                "并分别列出各类型明细，不要只统计同名的单一类型。"
            )
            count += 1
        instance_total = out.get("instanceTotal") if isinstance(out, dict) else None
        if instance_total:
            lines.append(f"所选范围实例总数：{instance_total}")
            count += 1
        # 实例明细注入上限：一次最多向 Prompt 注入 200 个实例的属性键值。
        # 上限与后端 limit 的最大值保持同步，用户问“全部展示”时能把所选范围（如 200 个能源管家设备）完整给到模型，
        # 避免后端已返回全部、这里又截掉一半，造成“统计有 200 个、明细只有几十条”的口径偏差。
        instance_detail_limit = 200
        # 实例：最多展示 200 个，附带属性键值与是否直接命中标记；
        # 动态检索会把邻近关联实例一并返回（matched=false），用于回答“关联到哪张工单/订单”类问题。
        node_labels: Dict[str, str] = {}
        shown_instances = 0
        for node in (nodes or [])[:instance_detail_limit]:
            if not isinstance(node, dict):
                continue
            uri = str(node.get("nodeUri") or node.get("id") or "")
            label = str(node.get("label") or node.get("localId") or uri)
            if uri:
                node_labels[uri] = label
            type_name = str(node.get("nodeTypeName") or node.get("nodeType") or "")
            parts = [f"实例：{label}（{type_name}）"]
            props = node.get("props") if isinstance(node.get("props"), dict) else {}
            prop_items: List[str] = []
            for k, v in list(props.items())[:8]:
                if v is None or str(v).strip() == "":
                    continue
                text = str(v).strip()
                if len(text) > 60:
                    text = text[:60] + "…"
                prop_items.append(f"{k}={text}")
            # 规则推导属性（如 Project.status <-> Site.status 从关联实例推导出的值）单独标注，
            # 让大模型知道这些属性来自本体规则推导而不是实例原始存储，避免与 props 混淆。
            derived = node.get("derivedProps") if isinstance(node.get("derivedProps"), dict) else {}
            for k, v in list(derived.items())[:4]:
                if v is None or str(v).strip() == "":
                    continue
                text = str(v).strip()
                if len(text) > 60:
                    text = text[:60] + "…"
                prop_items.append(f"{k}={text}（规则推导）")
            if prop_items:
                parts.append("属性：" + "，".join(prop_items))
            if node.get("matched") is False:
                parts.append("（关联实例）")
            lines.append("；".join(parts))
            count += 1
            shown_instances += 1
        # 明细条数说明：实例数量超过注入上限时，明确告知模型这次只给了前 N 条，
        # 要求回答中说明“共 X 个、以下为前 N 条明细”，避免模型把样本条数误当成全部明细或总量。
        total_instances = len(nodes or [])
        if total_instances > shown_instances:
            lines.append(
                f"明细条数：本次仅提供前 {shown_instances} 条实例明细（检索到 {total_instances} 条，"
                f"所选范围总数见上方统计）。回答时须写明“共 X 个，以下为前 {shown_instances} 条明细”，"
                "不要声称已列出全部实例。"
            )
            count += 1
        # 实例关系：最多展示 20 条边，格式“源实例 -[关系名]-> 目标实例”
        for edge in (edges or [])[:20]:
            if not isinstance(edge, dict):
                continue
            source_uri = str(edge.get("source") or "")
            target_uri = str(edge.get("target") or "")
            source = node_labels.get(source_uri) or str(edge.get("sourceLabel") or source_uri)
            target = node_labels.get(target_uri) or str(edge.get("targetLabel") or target_uri)
            relation = str(edge.get("label") or edge.get("relationKey") or "")
            lines.append(f"关系：{source} -[{relation}]-> {target}")
            count += 1
        # SPARQL 模式兜底：节点输出只有 rows 三元组（无 objectTypes/nodes），
        # 按 s/p/o 或任意列值格式化为可读文本，避免本体节点结果被静默丢弃。
        if not lines:
            for row in (out.get("rows") if isinstance(out, dict) else None) or []:
                if len(lines) >= 10:
                    break
                if isinstance(row, dict):
                    if {"s", "p", "o"}.issubset(row.keys()):
                        lines.append(f"{row.get('s')} {row.get('p')} {row.get('o')}")
                    else:
                        lines.append("；".join(f"{k}={v}" for k, v in row.items()))
                else:
                    lines.append(str(row))
                count += 1
        return "\n".join(lines), count

    def _collect_context_sources(
        self,
        node_id: str,
        state: WFState,
        config: Dict[str, Any],
    ) -> Tuple[List[Dict[str, Any]], List[Dict[str, Any]], List[str]]:
        """收集当前节点的上游上下文来源并生成注入文本块。

        规则：
        - 遍历上游祖先中的 kb / ontology 节点，读取其节点输出；
        - ``config.contextSources`` 为数组时只注入数组内的节点 ID（空数组表示不注入）；
          未配置时默认注入全部上游 kb / ontology 节点；
        - ``config.contextMode=manual`` 时关闭自动注入（仅保留模板变量手动引用）；
        - 兼容旧逻辑：没有上游 kb 节点但 state.context 非空时，仍取前 8 条上下文；
        - Skill 提示词仍由 LLM 节点追加到 system prompt，不在此生成块。

        返回：
            (blocks, sources_meta, warnings)：
            - blocks：注入文本块列表（title/text/nodeId/count）；
            - sources_meta：全部上游来源元信息（含未启用项，enabled=false）；
            - warnings：上下文采集告警。
        """
        inputs = state.get("inputs") or {}
        variables = state.get("variables") or {}
        warnings: List[str] = []
        context_mode = str(config.get("contextMode") or config.get("context_mode") or "auto").strip().lower()
        explicit_sources = config.get("contextSources")
        if not isinstance(explicit_sources, list):
            explicit_sources = None

        blocks: List[Dict[str, Any]] = []
        sources_meta: List[Dict[str, Any]] = []
        used_kb = False

        for aid in self._ancestor_ids(node_id):
            anode = self.node_map.get(aid) or {}
            atype = str(anode.get("type") or "").lower()
            label = str(anode.get("label") or aid)
            out = variables.get(aid) if isinstance(variables.get(aid), dict) else {}
            # 上游节点执行失败时会在输出中附带 warning（如本体查询降级为空结果），
            # 这里透传到 LLM 请求 warnings，供 Prompt 预览界面提示用户。
            if out.get("warning"):
                warnings.append(f"上游节点「{label}」{out.get('warning')}")
            if atype in ("kb", "knowledge", "retrieval"):
                enabled = context_mode != "manual" and (explicit_sources is None or aid in explicit_sources)
                hits = out.get("hits") or []
                sources_meta.append(
                    {"nodeId": aid, "nodeType": "kb", "label": label, "count": len(hits), "enabled": enabled}
                )
                if not enabled or not hits:
                    continue
                used_kb = True
                lines: List[str] = []
                for i, hit in enumerate(hits[:8], 1):
                    if isinstance(hit, dict):
                        content = str(hit.get("content") or hit.get("snippet") or "")
                        doc = str(hit.get("docName") or hit.get("title") or "")
                        lines.append((f"[{i}] {doc} " if doc else f"[{i}] ") + content)
                    else:
                        lines.append(f"[{i}] {hit}")
                blocks.append(
                    {
                        "nodeId": aid,
                        "nodeType": "kb",
                        "label": label,
                        "title": "【知识库参考资料】",
                        "text": "\n".join(lines),
                        "count": len(hits),
                    }
                )
            elif atype in ("ontology", "sparql"):
                enabled = context_mode != "manual" and (explicit_sources is None or aid in explicit_sources)
                text, count = self._format_ontology_block(out)
                sources_meta.append(
                    {"nodeId": aid, "nodeType": "ontology", "label": label, "count": count, "enabled": enabled}
                )
                if enabled and text:
                    blocks.append(
                        {
                            "nodeId": aid,
                            "nodeType": "ontology",
                            "label": label,
                            "title": "【本体匹配结果】",
                            "text": text,
                            "count": count,
                        }
                    )

        # 兼容旧逻辑：未找到上游 kb 节点但 state.context 非空时，仍取前 8 条作为参考资料
        if not used_kb and context_mode != "manual" and explicit_sources is None:
            context_list = state.get("context") or []
            if context_list:
                lines = []
                for i, item in enumerate(context_list[:8], 1):
                    if isinstance(item, dict):
                        doc = str(item.get("docName") or item.get("title") or "")
                        content = str(item.get("content") or item)
                    else:
                        doc, content = "", str(item)
                    lines.append((f"[{i}] {doc} " if doc else f"[{i}] ") + content)
                blocks.append(
                    {
                        "nodeId": "",
                        "nodeType": "kb",
                        "label": "工作流上下文",
                        "title": "【知识库参考资料】",
                        "text": "\n".join(lines),
                        "count": len(context_list[:8]),
                    }
                )
                sources_meta.append(
                    {"nodeId": "", "nodeType": "kb", "label": "工作流上下文", "count": len(context_list[:8]), "enabled": True}
                )
        return blocks, sources_meta, warnings

    def _build_llm_request(self, node: Dict[str, Any], state: WFState) -> Dict[str, Any]:
        """装配 LLM 节点的最终 messages、上下文来源与模型解析信息。

        LLM 节点执行与 Prompt 预览接口共用该方法，保证“预览看到的内容”与“实际发给模型的内容”一致。

        参数：
            node: LLM 节点定义。
            state: 当前工作流状态（含 inputs/variables/context）。

        返回：
            包含 system/user/messages、blocks、contextSources、warnings、模型解析字段的字典。
        """
        node_id = str(node.get("id"))
        config = node.get("config") or {}
        inputs = state.get("inputs") or {}
        variables = dict(state.get("variables") or {})
        ctx: Dict[str, Any] = {**inputs, **variables, "input": inputs}
        ctx.setdefault("question", inputs.get("question") or inputs.get("query") or inputs.get("prompt") or "")

        # 1. 自动装配上游知识库 / 本体上下文块
        if self.managed:
            ctx = _prompt_values(ctx)
        blocks, sources_meta, warnings = self._collect_context_sources(
            node_id, _prompt_values(state) if self.managed else state, config,
        )

        # 2. System Prompt：基础提示词 + 已命中 Skills
        system_prompt = (
            config.get("systemPrompt")
            or config.get("system_prompt")
            or inputs.get("systemPrompt")
            or "你是能源运营领域的智能助手。"
        )
        system_text = _render_template(system_prompt, ctx)
        skill_prompt = variables.get("skill_prompt")
        has_skill_prompt = isinstance(skill_prompt, str) and bool(skill_prompt.strip())
        # 找到最近的 Skill 祖先节点；contextSources 显式勾选时，未勾选的 Skill 节点不注入
        skill_ancestor = next(
            (
                aid
                for aid in reversed(self._ancestor_ids(node_id))
                if str((self.node_map.get(aid) or {}).get("type") or "").lower() in ("skill", "skills")
            ),
            "",
        )
        context_mode = str(config.get("contextMode") or config.get("context_mode") or "auto").strip().lower()
        explicit_sources = config.get("contextSources")
        if not isinstance(explicit_sources, list):
            explicit_sources = None
        skill_enabled = (
            context_mode != "manual"
            and (explicit_sources is None or not skill_ancestor or skill_ancestor in explicit_sources)
        )
        if has_skill_prompt and skill_enabled:
            system_text = f"{system_text}\n\n【已命中 Skills】\n{skill_prompt}"
        # 存在 Skill 祖先节点或入口全局注入时都记录上下文来源，便于预览展示命中数量（包括 0 命中）
        if skill_ancestor or has_skill_prompt:
            skill_label = str((self.node_map.get(skill_ancestor) or {}).get("label") or "已命中 Skills")
            matched_skills = variables.get("matched_skills")
            if isinstance(matched_skills, list):
                skill_count = len(matched_skills)
            else:
                skill_count = 1 if has_skill_prompt else 0
            sources_meta.append(
                {
                    "nodeId": skill_ancestor,
                    "nodeType": "skill",
                    "label": skill_label,
                    "count": skill_count,
                    "enabled": skill_enabled,
                }
            )

        # 3. User Prompt：上下文块前置 + 渲染后的用户模板
        prompt = (
            config.get("userPrompt")
            or config.get("user_prompt")
            or config.get("prompt")
            or config.get("desc")
            or "请处理以下输入：{{input}}"
        )
        user_text = _render_template(prompt, ctx)
        if not user_text.strip():
            user_text = json.dumps(ctx["input"], ensure_ascii=False)
        if blocks:
            block_text = "\n\n".join(f"{b['title']}\n{b['text']}" for b in blocks)
            user_text = f"{block_text}\n\n{user_text}"

        messages: List[Dict[str, Any]] = [{"role": "system", "content": system_text}]
        # 关联问数已在本轮权限下重新解析指代，不能从历史回答中补出本次没有命中的事实。
        related = [out for block in blocks if block.get("nodeType") == "ontology"
                   and isinstance(out := variables.get(block["nodeId"]), dict) and out.get("mode") == "related"]
        history = None if related else inputs.get("history")
        if isinstance(history, list):
            limit = 6 if self.managed else 10
            for item in history[-limit:]:
                if not isinstance(item, dict):
                    continue
                role = str(item.get("role") or "")
                content = item.get("content")
                if role in ("user", "assistant") and isinstance(content, str) and content.strip():
                    messages.append({"role": role, "content": content[:800] if self.managed else content})
        messages.append({"role": "user", "content": user_text})

        # 4. 模型解析：节点指定 > 智能体/请求指定 > 全局默认
        node_model_cfg = config.get("model")
        input_model = inputs.get("model")
        if (
            isinstance(node_model_cfg, str)
            and node_model_cfg.strip()
            and node_model_cfg.strip() not in ("默认", "default", "auto")
        ):
            model: Optional[str] = node_model_cfg.strip()
            model_source = "node"
        elif (
            isinstance(input_model, str)
            and input_model.strip()
            and input_model.strip() not in ("默认", "default", "auto")
        ):
            model = input_model.strip()
            model_source = "agent"
        else:
            model = None
            model_source = "default"
        use_input_model_config = (
            not node_model_cfg
            or not input_model
            or str(node_model_cfg).strip() == str(input_model).strip()
        )
        model_config = inputs.get("model_config") if use_input_model_config else None
        model_configs = inputs.get("model_configs") if isinstance(inputs.get("model_configs"), dict) else None
        resolved_model = model or settings.llm_model
        model_config_resolved = bool(model_config) or bool(
            isinstance(model_configs, dict) and resolved_model in model_configs
        )
        if self.managed:
            model = resolved_model = managed_qa.MODEL
            model_source = "managed"
            model_config = model_configs = None
            model_config_resolved = True
        return {
            "nodeId": node_id,
            "nodeLabel": str(node.get("label") or node_id),
            "config": config,
            "system": system_text,
            "user": user_text,
            "messages": messages,
            "blocks": blocks,
            "related": related[0] if len(related) == len(blocks) == 1 else None,
            "contextSources": sources_meta,
            "warnings": warnings,
            "model": model,
            "resolvedModel": resolved_model,
            "modelSource": model_source,
            "modelConfig": model_config,
            "modelConfigs": model_configs,
            "modelConfigResolved": model_config_resolved,
            "temperature": config.get("temperature"),
            "maxTokens": config.get("maxTokens") or config.get("max_tokens"),
        }

    async def _execute_node(self, node: Dict[str, Any], state: WFState) -> Tuple[Dict[str, Any], Dict[str, Any]]:
        """返回 (输出, 状态增量)。

        按节点类型执行具体逻辑。通用上下文构造：
        - ``ctx`` 合并输入变量、运行时变量，并附加 ``input`` 指向完整输入；
        - ``question`` 缺省时依次回退 inputs 中的 question/query/prompt。

        支持的节点类型及行为：
        - start：输出 inputs；
        - end：回溯查找上游 LLM/智能体节点输出或变量，汇总为最终 content/result；
        - agent_auto/tool_agent/autonomous/auto_agent：调用智能体运行时（含工具/Skills/MCP）；
        - llm/agent/chatflow：渲染提示词并流式调用 LLM，注入上下文与 skill_prompt；
        - skill/skills：按问题匹配 Skills，输出 matched/skill_prompt/tool_keys；
        - kb/knowledge/retrieval：向量化查询并检索 pgvector，命中追加到 context；
        - ontology/sparql：调用后端 SPARQL 接口查询本体图数据（失败降级为 warning）；
        - tool：委托 ``_execute_tool`` 执行内置/MCP/自定义工具；
        - condition/branch：按分支条件求值确定目标节点，写入 branch_target；
        - human/approval/review：推送等待审核事件并调用 LangGraph interrupt 挂起；
        - http：发起外部 HTTP 请求（支持模板渲染 URL/请求体）；
        - code/db/database：PoC 环境受控透传，不执行任意脚本；
        - 其他：未知类型透传输入。

        参数：
            node: 节点定义（id/type/label/config）。
            state: 当前工作流状态。

        返回：
            ``(output, updates)``：output 为该节点输出字典；updates 为需要写回图状态的特殊增量
            （如 context、branch_target、variables 等）。

        异常：
            AIError: 配置缺失或外部调用失败时抛出（如 HTTP 节点未配置 URL、Embedding 未配置）。
            GraphInterrupt: 人工审核节点触发的中断，用于挂起工作流。
        """
        node_id = str(node.get("id"))
        node_type = str(node.get("type") or "llm").lower()
        label = node.get("label") or node_id
        config = node.get("config") or {}
        inputs = state.get("inputs") or {}
        variables = dict(state.get("variables") or {})
        # 模板渲染与条件求值使用的上下文：输入变量 + 运行时变量 + input 引用
        ctx: Dict[str, Any] = {**inputs, **variables, "input": inputs}
        # question 缺省回退链：inputs.question → inputs.query → inputs.prompt
        ctx.setdefault("question", inputs.get("question") or inputs.get("query") or inputs.get("prompt") or "")
        if self.managed:
            ctx = _prompt_values(ctx)
        context_list = list(state.get("context") or [])

        output: Dict[str, Any] = {}
        updates: Dict[str, Any] = {}

        if node_type == "start":
            # 开始节点：原样透传输入
            output = {"inputs": inputs}
        elif node_type == "end":
            # 结束节点：按优先级推导最终回答文本
            answer = ""
            # 优先级 1：逆序查找最近的上游 LLM/智能体节点输出中的 content
            for n in reversed(self.nodes):
                nid = str(n.get("id"))
                if nid == node_id:
                    continue
                if str(n.get("type") or "").lower() in (
                    "llm", "agent", "chatflow", "agent_auto", "tool_agent", "autonomous", "auto_agent",
                ):
                    out = variables.get(nid)
                    if isinstance(out, dict) and out.get("content"):
                        answer = str(out.get("content"))
                        break
            # 优先级 2：变量表中的顶层 content/result
            if not answer:
                for key in ("content", "result"):
                    val = variables.get(key)
                    if isinstance(val, str) and val.strip():
                        answer = val
                        break
            # 优先级 3：逆序查找任意非 start 节点的输出（content/result/message 或 JSON 序列化）
            if not answer:
                for n in reversed(self.nodes):
                    nid = str(n.get("id"))
                    if nid == node_id or str(n.get("type") or "").lower() == "start":
                        continue
                    out = variables.get(nid)
                    if not out:
                        continue
                    if isinstance(out, dict):
                        for key in ("content", "result", "message"):
                            val = out.get(key)
                            if isinstance(val, str) and val.strip():
                                answer = val
                                break
                    if not answer:
                        answer = json.dumps(out, ensure_ascii=False)[:2000]
                    break
            # 优先级 4：图状态中的 output、变量 result 或原始输入
            if not answer:
                result_val = state.get("output") or variables.get("result") or inputs
                if isinstance(result_val, str):
                    answer = result_val
                elif isinstance(result_val, dict):
                    answer = str(result_val.get("content") or result_val.get("result") or "")
            output = {"result": answer or variables.get("result") or inputs, "content": answer}
        elif node_type in ("agent_auto", "tool_agent", "autonomous", "auto_agent"):
            # 自主智能体节点：委托 run_agent_stream 执行完整的 Skills + 工具调用循环
            # 用户提示词支持模板渲染，缺省为 {{question}}
            question = _render_template(
                config.get("userPrompt")
                or config.get("user_prompt")
                or config.get("prompt")
                or "{{question}}",
                ctx,
            ).strip()
            if not question:
                question = str(ctx.get("question") or inputs.get("question") or "")
            # 过滤可用工具：节点配置了 tools 时按 name/id 匹配，否则透传全部输入工具
            available_tools = inputs.get("tools") if isinstance(inputs.get("tools"), list) else []
            cfg_tools = config.get("tools")
            if isinstance(cfg_tools, str):
                cfg_tools = [x.strip() for x in re.split(r"[,，]", cfg_tools) if x.strip()]
            if isinstance(cfg_tools, list) and cfg_tools:
                wanted = {str(x) for x in cfg_tools}
                tools_payload = [
                    t for t in available_tools
                    if isinstance(t, dict)
                    and (str(t.get("name")) in wanted or str(t.get("id")) in wanted)
                ]
            else:
                tools_payload = available_tools
            # 节点级模型优先；"默认/default/auto" 占位值视为未指定
            node_model = config.get("model") or inputs.get("model")
            if isinstance(node_model, str) and node_model.strip() in ("默认", "default", "auto"):
                node_model = None
            input_model = inputs.get("model")
            # 仅当节点未指定模型，或节点模型与请求输入模型一致时，才透传请求的 model_config，
            # 避免把针对默认模型的密钥用于节点显式指定的其他模型
            use_input_model_config = (
                not config.get("model")
                or not input_model
                or str(config.get("model")).strip() == str(input_model).strip()
            )
            # 组装智能体运行时请求参数（字段与 AgentChatRequest 对齐）
            agent_payload: Dict[str, Any] = {
                "agent_name": label,
                "question": question,
                "system_prompt": _render_template(
                    config.get("systemPrompt")
                    or config.get("system_prompt")
                    or inputs.get("systemPrompt")
                    or "",
                    ctx,
                ),
                "history": inputs.get("history") if isinstance(inputs.get("history"), list) else [],
                "tools": tools_payload,
                "skills": config.get("skills") if isinstance(config.get("skills"), list) else (inputs.get("skills") or []),
                "space_ids": inputs.get("spaceIds") or inputs.get("space_ids") or [],
                "mcp_servers": inputs.get("mcp_servers") if isinstance(inputs.get("mcp_servers"), list) else [],
                "model": node_model,
                "model_config": inputs.get("model_config") if use_input_model_config else None,
                "model_configs": inputs.get("model_configs") if isinstance(inputs.get("model_configs"), dict) else None,
                "kb_top_k": inputs.get("kbTopK") or inputs.get("kb_top_k") or 5,
                "tenant_id": self._tenant(inputs),
                "trace_id": inputs.get("traceId") or inputs.get("trace_id") or "",
            }
            if self.managed:
                node_model = managed_qa.MODEL
                agent_payload.update(
                    model=node_model, managed_approved=True, model_config=None, model_configs=None,
                    mcp_servers=[], tools=[],
                )
            full: List[str] = []
            tool_calls: List[Any] = []
            skills_hit: List[Any] = []
            # 消费智能体运行时的 SSE 事件，转换为工作流事件继续向外推送
            async for raw_ev in run_agent_stream(agent_payload):
                ev_name = raw_ev.get("event")
                raw_data = raw_ev.get("data")
                try:
                    ev_data = json.loads(raw_data) if isinstance(raw_data, str) else (raw_data or {})
                except Exception:  # noqa: BLE001
                    ev_data = {"content": raw_data}
                if ev_name == "delta":
                    chunk = str(ev_data.get("content") or "")
                    if chunk:
                        full.append(chunk)
                        # delta 事件附带 node_id，便于前端定位到具体节点
                        await self.emit("delta", {"node_id": node_id, "content": chunk})
                elif ev_name == "tool":
                    # 透传工具调用/发现事件
                    await self.emit("tool", ev_data)
                elif ev_name == "skill":
                    # 透传 Skills 命中事件
                    await self.emit("skill", ev_data)
                elif ev_name == "end":
                    # 记录工具调用摘要与命中 Skills；若流式过程无文本则回退使用 end 的完整内容
                    if isinstance(ev_data.get("toolCalls"), list):
                        tool_calls = ev_data.get("toolCalls") or []
                    if isinstance(ev_data.get("skills"), list):
                        skills_hit = ev_data.get("skills") or []
                    if ev_data.get("content") and not full:
                        full.append(str(ev_data.get("content")))
                elif ev_name == "error":
                    # 智能体运行时返回错误事件时，转为异常交由节点包装层处理（重试/错误路由）
                    raise AIError(
                        int(ev_data.get("code") or ERR_MODEL_CALL_FAILED),
                        str(ev_data.get("message") or "自主智能体节点执行失败"),
                    )
            output = {
                "content": "".join(full),
                "toolCalls": tool_calls,
                "skills": skills_hit,
                "model": node_model or settings.llm_model,
            }
        elif node_type in ("llm", "agent", "chatflow"):
            # 普通 LLM 节点：由 _build_llm_request 统一装配上下文（上游本体/知识库/Skill）与模型解析
            req = self._build_llm_request(node, state)
            facts = req["related"]
            if facts and (facts["status"] != "ok" or facts.get("directAnswer")):
                # 澄清、缺数据及容易混淆类型或归属的结果均采用图谱直接生成的回答。
                content = facts.get("directAnswer") or facts["answer"]
                await self.emit("delta", {"node_id": node_id, "content": content})
                return {"content": content, "modelSource": "ontology",
                        "contextSources": req["contextSources"]}, updates
            full: List[str] = []
            reasoning_parts: List[str] = []
            if self.managed:
                events = managed_qa.chat_events(req["messages"], purpose="workflow")
            else:
                events = stream_chat_events(
                    req["messages"],
                    temperature=req["temperature"],
                    max_tokens=req["maxTokens"],
                    model=req["model"],
                    model_config=req["modelConfig"],
                    model_configs=req["modelConfigs"],
                )
            async for ev in events:
                if ev.get("type") == "reasoning":
                    # 模型思考过程增量：以 reasoning 事件推送（含 node_id）
                    reasoning_delta = ev.get("content") or ""
                    if reasoning_delta:
                        reasoning_parts.append(reasoning_delta)
                        await self.emit("reasoning", {"node_id": node_id, "content": reasoning_delta})
                    continue
                delta = ev.get("content") or ""
                full.append(delta)
                # 每个文本增量以带 node_id 的 delta 事件推送
                await self.emit("delta", {"node_id": node_id, "content": delta})
            output = {
                "content": "".join(full),
                "model": req["resolvedModel"],
                "modelSource": req["modelSource"],
                "contextSources": req["contextSources"],
            }
            if reasoning_parts:
                output["reasoning"] = "".join(reasoning_parts)
        elif node_type in ("skill", "skills"):
            # Skills 匹配节点：根据问题匹配 Skills 并生成拼接提示词与工具键，供后续节点使用
            # 匹配范围规则（P0-04 修复）：
            # 1) 节点显式配置了 skills（包括空数组 []）时严格按节点配置匹配，[] 表示该节点不绑定任何 Skill；
            # 2) 仅当旧版图完全没有配置 skills 字段（None 或空字符串）时，才兼容回退到入口传入的 inputs.skills。
            #    不能用 `or` 判断，否则 config.skills=[] 会被当成假值而回退到「全部启用 Skills」。
            configured_skills = config.get("skills")
            if configured_skills is None or configured_skills == "":
                skills = inputs.get("skills") or []
            else:
                skills = configured_skills
            # 兼容 skills 以 JSON 字符串形式配置
            if isinstance(skills, str):
                try:
                    skills = json.loads(skills)
                except Exception:  # noqa: BLE001
                    skills = []
            question = str(ctx.get("question") or inputs.get("question") or inputs.get("query") or "")
            matched = match_skills(question, skills if isinstance(skills, list) else [])
            # 将命中 Skill 的提示词拼接；额外支持节点配置的补充 prompt 模板
            prompt = "\n\n".join(
                f"【{m.get('name')}】\n{m.get('prompt')}" for m in matched if m.get("prompt")
            )
            extra = _render_template(config.get("prompt") or "", ctx).strip()
            if extra:
                prompt = f"{prompt}\n\n{extra}".strip()
            # 对外公开的命中信息（不暴露完整 prompt 正文）
            public_matched = [
                {
                    k: m.get(k)
                    for k in (
                        "id",
                        "name",
                        "trigger",
                        "tools",
                        "promptPreview",
                        "effect",
                        "score",
                        "rank",
                        "matchedBy",
                    )
                }
                for m in matched
            ]
            # 汇总命中的内置工具键（去重并排序）
            tool_keys = sorted({k for m in matched for k in (m.get("toolKeys") or [])})
            output = {
                "matched": public_matched,
                # 同时输出 matched_skills，供 LLM 节点上下文来源统计与变量覆盖（兼容旧字段 matched）
                "matched_skills": public_matched,
                "count": len(public_matched),
                "skill_prompt": prompt,
                "tool_keys": tool_keys,
            }
        elif node_type in ("kb", "knowledge", "retrieval"):
            # 知识检索节点：模板渲染查询 → Embedding → pgvector 相似度检索
            query_tpl = config.get("query") or config.get("queryTemplate") or "{{question}}"
            query = _render_template(query_tpl, ctx).strip() or str(ctx.get("question") or "")
            top_k = int(config.get("topK") or config.get("top_k") or 5)
            threshold = float(config.get("threshold") or 0.0)
            hits = await self._search_knowledge(
                query, inputs,
                space_ids=config.get("spaceIds") or config.get("space_ids") or inputs.get("spaceIds") or inputs.get("space_ids"),
                top_k=top_k,
                threshold=threshold,
            )
            output = {"query": query, "hits": hits, "count": len(hits)}
            # 将命中片段追加到工作流上下文，供后续 LLM 节点引用
            context_list.extend(hits)
            updates["context"] = context_list
        elif node_type in ("ontology", "sparql"):
            # 本体节点支持两种模式：
            # 1) match（按本体匹配）：选择本体对象类型 + 关键词模板，调用内部结构化查询接口，
            #    返回选中对象类型的属性/关系/规则 + 匹配到的图谱实例节点；
            # 2) sparql（自定义 SPARQL）：保留原有只读 SPARQL 查询方式。
            tenant = self._tenant(inputs)
            # 解析本体对象类型列表：支持数组或逗号/空格分隔字符串
            raw_types = config.get("objectTypes") or config.get("object_types") or []
            if isinstance(raw_types, str):
                selected_types = [t.strip() for t in re.split(r"[,，\s]+", raw_types) if t.strip()]
            elif isinstance(raw_types, list):
                selected_types = [str(t).strip() for t in raw_types if str(t).strip()]
            else:
                selected_types = []
            # 未显式配置 mode 时做兼容推断：
            # 旧工作流只有 sparql → 继续走 sparql；配置了 objectTypes/keyword → 走 match
            mode = str(config.get("mode") or config.get("matchMode") or "").strip().lower()
            if not mode:
                mode = "match" if (selected_types or config.get("keyword")) else "sparql"

            if mode == "related":
                caller = self.caller
                if (not caller.get("X-User-Id", "").isdigit() or not caller.get("X-Data-Scope")
                        or not caller.get("X-Tenant-Id")
                        or self.tenant_id and self.tenant_id != caller.get("X-Tenant-Id")):
                    raise AIError(ERR_WORKFLOW_FAILED, "本体关联查询需要有效的登录身份和数据权限。")
                question = _render_template(str(config.get("keyword") or "{{question}}"), ctx).strip()
                try:
                    data = await self._call_backend(
                        "POST", "/api/internal/ontology/related",
                        json={"objectTypes": selected_types}, headers=dict(caller),
                    )
                except httpx.HTTPStatusError as exc:
                    if exc.response.status_code == 413:
                        raise AIError(ERR_WORKFLOW_FAILED, "本体问数范围过大，请缩小所选对象类型。") from exc
                    if exc.response.status_code in (401, 403):
                        raise AIError(ERR_WORKFLOW_FAILED, "当前账号没有本体关联查询权限。") from exc
                    raise AIError(ERR_WORKFLOW_FAILED, "本体图谱服务查询失败，请检查服务状态和查询范围。") from exc
                except httpx.HTTPError as exc:
                    raise AIError(ERR_WORKFLOW_FAILED, "本体图谱服务暂不可用，请稍后重试。") from exc
                # 关联查询模式的实例上限：未配置时取 200，与 match 模式及后端默认值保持一致
                graph = QuestionGraph(data, config.get("limit") or 200)
                output = graph.query(question, inputs.get("history"))
            elif mode in ("match", "structured", "object"):
                # 关键词模板默认取工作流问题，支持 {{question}} / {{nodeId.field}} 变量
                keyword = _render_template(str(config.get("keyword") or "{{question}}"), ctx).strip()
                try:
                    # 匹配模式实例上限默认 200（与后端默认值一致），保证“全部展示”类问句能拿到完整清单
                    limit = int(config.get("limit") or 200)
                except (TypeError, ValueError):
                    limit = 200
                limit = min(max(limit, 1), 500)
                try:
                    data = await self._call_backend(
                        "POST",
                        "/api/internal/ontology/query",
                        json={"objectTypes": selected_types, "keyword": keyword, "limit": limit},
                        headers={"X-Tenant-Id": tenant},
                    )
                    object_types = (data.get("objectTypes") if isinstance(data, dict) else None) or []
                    nodes = (data.get("nodes") if isinstance(data, dict) else None) or []
                    # 动态检索会在实例节点之外返回实例之间的关系边（含关系中文名与两端标签），
                    # 供 LLM 在回答中给出关联依据；旧后端不返回时默认为空列表保持兼容。
                    edges = (data.get("edges") if isinstance(data, dict) else None) or []
                    matched_terms = (data.get("matchedTerms") if isinstance(data, dict) else None) or []
                    # 显式勾选对象类型时，后端会返回所选范围的全量实例统计，供 LLM 准确回答数量类问题
                    scope_counts = (data.get("scopeCounts") if isinstance(data, dict) else None) or []
                    instance_total = (data.get("instanceTotal") if isinstance(data, dict) else None) or 0
                    output = {
                        "mode": "match",
                        "keyword": keyword,
                        "selectedObjectTypes": selected_types,
                        "matchedTerms": matched_terms,
                        "objectTypes": object_types,
                        "nodes": nodes,
                        "edges": edges,
                        "scopeCounts": scope_counts,
                        "instanceTotal": instance_total,
                        # rows 兼容旧模板 {{nodeId.rows}} 引用，返回匹配到的图谱实例节点
                        "rows": nodes,
                        "count": len(object_types) + len(nodes),
                    }
                except Exception as exc:  # noqa: BLE001
                    # 本体匹配失败降级为空结果并附带 warning，不中断工作流
                    logger.warning("ontology node match failed: %s", exc)
                    output = {
                        "mode": "match",
                        "keyword": keyword,
                        "selectedObjectTypes": selected_types,
                        "matchedTerms": [],
                        "objectTypes": [],
                        "nodes": [],
                        "edges": [],
                        "scopeCounts": [],
                        "instanceTotal": 0,
                        "rows": [],
                        "count": 0,
                        "warning": f"本体匹配失败：{exc}",
                    }
            else:
                # 自定义 SPARQL 模式：调用后端只读 SPARQL 接口；未配置查询时使用默认 ABox 全量查询
                query = config.get("sparql") or config.get("query")
                if not query:
                    query = (
                        "SELECT ?s ?p ?o WHERE { GRAPH <urn:ontology:abox:default> "
                        "{ ?s ?p ?o } } LIMIT 50"
                    )
                query = _render_template(query, ctx)
                try:
                    data = await self._call_backend(
                        "POST",
                        "/api/graph/sparql",
                        json={"query": query, "tenantId": tenant},
                        headers={"X-Tenant-Id": tenant},
                    )
                    rows = data.get("rows") if isinstance(data, dict) else data
                    output = {"mode": "sparql", "rows": rows or [], "count": len(rows or []), "sparql": query}
                except Exception as exc:  # noqa: BLE001
                    # 本体查询失败降级为空结果并附带 warning，不中断工作流
                    logger.warning("ontology node query failed: %s", exc)
                    output = {
                        "mode": "sparql",
                        "rows": [],
                        "count": 0,
                        "sparql": query,
                        "warning": f"本体查询失败：{exc}",
                    }
        elif node_type == "tool":
            # 工具节点：内置工具（知识检索/本体查询/工单/通知）、MCP 工具或自定义工具
            output = await self._execute_tool(config, ctx, inputs, state)
        elif node_type in ("condition", "branch"):
            # 条件分支节点：按 branches 顺序求值，首个命中分支的 target 作为跳转目标
            branches = config.get("branches") or []
            target = ""
            matched_condition = ""
            for idx, branch in enumerate(branches):
                cond = branch.get("condition") if isinstance(branch, dict) else None
                # 分支本身也可直接作为条件字典（未嵌套 condition 字段时）
                if cond is None and isinstance(branch, dict):
                    cond = branch
                if evaluate_condition(cond, {**ctx, **variables}):
                    target = str(branch.get("target") or "") if isinstance(branch, dict) else ""
                    matched_condition = str(cond)
                    break
            # 未命中任何分支：回退到 defaultTarget/default
            if not target:
                default_target = str(config.get("defaultTarget") or config.get("default") or "")
                if default_target:
                    target = default_target
            # 仍无目标：取第一条出边的目标节点
            if not target:
                outgoing = [str(e.get("target")) for e in self.edges if str(e.get("source")) == node_id]
                target = outgoing[0] if outgoing else ""
            output = {"matched": target, "condition": matched_condition, "branches": len(branches)}
            # 写入 branch_target，供 LangGraph 条件路由函数读取
            updates["branch_target"] = target
        elif node_type in ("human", "approval", "review"):
            # 人工审核节点：先推送 waiting_approval 事件，再调用 interrupt 挂起等待外部审核
            message = _render_template(
                config.get("message") or "请审核工作流执行结果，通过后继续执行",
                {**ctx, **variables},
            )
            await self.emit(
                "tool",
                {
                    "name": "approval",
                    "node_id": node_id,
                    "label": label,
                    "status": "waiting_approval",
                    "message": message,
                    "payload": {"inputs": inputs, "variables": variables},
                },
            )
            # LangGraph interrupt 会抛出中断信号，由检查点保存状态并结束本次执行
            decision = interrupt(
                {
                    "node_id": node_id,
                    "label": label,
                    "message": message,
                    "inputs": inputs,
                    "variables": variables,
                }
            )
            # 恢复时 interrupt 返回外部传入的 decision：兼容字典或布尔值
            if isinstance(decision, dict):
                approved = bool(decision.get("approved", True))
                comment = decision.get("comment", "")
                reviewer = decision.get("reviewer", "")
            else:
                approved = bool(decision)
                comment = ""
                reviewer = ""
            output = {"approved": approved, "comment": comment, "reviewer": reviewer}
            # 审核拒绝时在变量中标记 _rejected，便于后续节点/路由判断
            if not approved:
                updates["variables"] = {**variables, "_rejected": True}
        elif node_type == "http":
            if settings.sqw_public_sandbox:
                raise AIError(ERR_SANDBOX_RESTRICTED, "公开演示环境未开放自定义 HTTP 节点", http_status=403)
            # HTTP 节点：对 URL、请求头、请求体做模板渲染后发起外部请求
            method = str(config.get("method") or "GET").upper()
            url = _render_template(config.get("url") or "", ctx)
            headers = config.get("headers") or {}
            # headers 兼容字典或 JSON 字符串
            if isinstance(headers, str):
                try:
                    headers = json.loads(headers)
                except Exception:  # noqa: BLE001
                    headers = {}
            body = config.get("body")
            if isinstance(body, str):
                body = _render_template(body, ctx)
            if not url:
                raise AIError(ERR_WORKFLOW_FAILED, "HTTP 节点未配置 URL")
            try:
                async with httpx.AsyncClient(timeout=float(config.get("timeout") or 15)) as client:
                    resp = await client.request(method, url, headers=headers, json=body if body else None)
                    # 响应文本截断 4000 字；优先按 JSON 解析，失败则保留文本
                    text = resp.text[:4000]
                    try:
                        parsed = resp.json()
                    except Exception:  # noqa: BLE001
                        parsed = None
                    output = {"status": resp.status_code, "body": parsed if parsed is not None else text}
            except Exception as exc:  # noqa: BLE001
                raise AIError(ERR_WORKFLOW_FAILED, f"HTTP 节点请求失败：{exc}") from exc
        elif node_type in ("code", "db", "database"):
            # 代码/数据库节点：PoC 环境不执行任意脚本或 SQL，仅受控透传输入
            output = {
                "note": "PoC 环境代码/数据库节点以受控透传方式执行，不直接运行任意脚本",
                "input": inputs,
                "nodeType": node_type,
            }
        else:
            # 未知节点类型：透传输入并附带提示
            output = {"note": f"未知节点类型 {node_type}，已透传输入", "input": inputs}

        return output, updates

    async def _execute_tool(
        self, config: Dict[str, Any], ctx: Dict[str, Any], inputs: Dict[str, Any], state: WFState
    ) -> Dict[str, Any]:
        """执行 tool 节点配置的工具调用。

        支持的工具类别：
        - 知识检索（kb_search / knowledge_search / 知识检索）：Embedding 后检索 pgvector；
        - 本体查询（ontology_query / sparql / 本体查询）：调用后端 SPARQL 接口；
        - 创建工单（create_workorder / workorder / 创建工单）：调用后端工单接口；
        - 通知发送（notify / notification / 通知发送工具）：PoC 受控模拟，仅返回结果；
        - MCP 工具：工具名以 ``mcp:`` 开头或配置了 mcpServer/mcpTool 时，按配置查找 MCP 服务，
          新建客户端连接后调用 tools/call，并确保 finally 关闭；
        - 其他：自定义工具受控回显（返回描述模板渲染结果、参数与输入）。

        参数：
            config: 工具节点配置（tool/toolName/name、params/arguments、query、sparql、mcpServer 等）。
            ctx: 模板渲染上下文。
            inputs: 工作流输入（含 tenantId、embedding_config、spaceIds、mcp_servers 等）。
            state: 当前工作流状态。

        返回：
            包含 tool 字段与工具执行结果/命中的字典。

        异常：
            AIError: Embedding 未配置（60002）、MCP 服务/工具未配置或调用失败（60005）。
        """
        raw_tool = str(config.get("tool") or config.get("toolName") or config.get("name") or "").strip()
        tool_name = raw_tool.lower()
        params = config.get("params") or config.get("arguments") or {}
        # params 为字符串时先模板渲染再按 JSON 解析，解析失败按空字典处理
        if isinstance(params, str):
            try:
                params = json.loads(_render_template(params, ctx))
            except Exception:  # noqa: BLE001
                params = {}
        # 自建工具分流（P1-01 / T22）：画布上用 "tool:<id>" 选择平台「工具与模型」中的自建工具，
        # 或通过 toolId/tool_id 指定；工具配置由后端随 inputs.tools 下发（含类型、地址、模板与鉴权）。
        configured_ref = ""
        if tool_name.startswith("tool:"):
            configured_ref = raw_tool[5:].strip()
        else:
            configured_ref = str(config.get("toolId") or config.get("tool_id") or "").strip()
        if configured_ref:
            candidates = inputs.get("tools") if isinstance(inputs.get("tools"), list) else []
            configured_tool = next(
                (t for t in candidates if isinstance(t, dict) and str(t.get("id")) == configured_ref),
                None,
            )
            if configured_tool is None:
                raise AIError(ERR_WORKFLOW_FAILED, f"工具不存在或未启用：{configured_ref}")
            tool_type = str(configured_tool.get("toolType") or configured_tool.get("tool_type") or "").upper()
            if tool_type != "HTTP":
                raise AIError(ERR_WORKFLOW_FAILED, f"暂不支持的工具类型：{tool_type or 'BUILTIN'}")
            # 渲染上下文合并工作流上下文与输入参数，供 URL/请求头/请求体模板取值
            render_ctx = {**ctx, **inputs}
            success, http_result, http_error = await call_http_tool(
                configured_tool, params if isinstance(params, dict) else {}, render_ctx
            )
            if not success:
                # 沙箱拦截保留专用错误码与 403 状态码，其余执行失败按工作流失败返回
                if settings.sqw_public_sandbox:
                    raise AIError(ERR_SANDBOX_RESTRICTED, http_error, http_status=403)
                raise AIError(ERR_WORKFLOW_FAILED, http_error)
            return {
                "tool": str(configured_tool.get("name") or raw_tool),
                "toolId": configured_tool.get("id"),
                "params": params,
                "result": http_result,
            }
        tenant = self._tenant(inputs)
        if tool_name in ("kb_search", "knowledge_search", "知识检索"):
            # 知识检索工具：问题优先取 config.query，其次上下文中的 question/input
            query = str(config.get("query") or ctx.get("question") or ctx.get("input") or "")
            if self.managed and config.get("query"):
                query = _render_template(config["query"], ctx).strip() or str(ctx.get("question") or "")
            hits = await self._search_knowledge(
                query, inputs,
                space_ids=config.get("spaceIds") or params.get("spaceIds") or inputs.get("spaceIds") or inputs.get("space_ids"),
                top_k=int(config.get("topK") or params.get("topK") or 5),
                threshold=float(config.get("threshold") or params.get("threshold") or 0.0),
            )
            return {"tool": tool_name, "query": query, "hits": hits, "count": len(hits)}
        if tool_name in ("ontology_query", "sparql", "本体查询"):
            # 本体查询工具：未配置 SPARQL 时按租户默认 ABox 图查询前 50 条三元组
            query = str(config.get("sparql") or params.get("sparql") or "")
            if not query:
                query = (
                    f"SELECT ?s ?p ?o WHERE {{ GRAPH <urn:ontology:abox:{tenant}> "
                    "{ ?s ?p ?o } } LIMIT 50"
                )
            data = await self._call_backend(
                "POST",
                "/api/graph/sparql",
                json={"query": query, "tenantId": tenant},
                headers={"X-Tenant-Id": tenant},
            )
            rows = data.get("rows") if isinstance(data, dict) else data
            return {"tool": tool_name, "rows": rows or [], "count": len(rows or [])}
        if tool_name in ("create_workorder", "workorder", "创建工单"):
            # 创建工单工具：描述字段支持模板渲染并截断 1000 字，来源默认 Workflow
            payload = {
                "title": config.get("title") or ctx.get("title") or "工作流自动生成工单",
                "source": config.get("source") or "Workflow",
                "priority": config.get("priority") or "中",
                "assignee": config.get("assignee") or "工程师甲",
                "description": _render_template(config.get("description") or "{{input}}", ctx)[:1000],
                "alarmId": ctx.get("alarmId") or inputs.get("alarmId"),
            }
            data = await self._call_backend(
                "POST",
                "/api/workflow/tools/workorder",
                json=payload,
                headers={"X-Tenant-Id": tenant},
            )
            return {"tool": tool_name, "workOrder": data}
        if tool_name in ("notify", "notification", "通知发送工具"):
            # 通知发送工具：PoC 环境仅返回模拟发送结果
            return {
                "tool": tool_name,
                "sent": True,
                "target": config.get("target") or "运维值班",
                "message": _render_template(config.get("message") or "{{input}}", ctx)[:500],
            }
        if tool_name.startswith("mcp:") or config.get("mcpServer") or config.get("mcpTool"):
            # MCP 工具：解析服务标识与原始工具名
            server_key = str(config.get("mcpServer") or "")
            original_tool = str(config.get("mcpTool") or config.get("toolName") or "")
            # 支持 mcp:{server}:{tool} 形式的工具名
            if tool_name.startswith("mcp:"):
                parts = tool_name.split(":", 2)
                if len(parts) >= 2:
                    server_key = parts[1]
                if len(parts) >= 3 and not original_tool:
                    original_tool = parts[2]
            servers = inputs.get("mcp_servers") if isinstance(inputs.get("mcp_servers"), list) else []
            target = None
            # 按服务 id 或 name 匹配目标 MCP 服务配置
            for server in servers:
                if not isinstance(server, dict):
                    continue
                if server_key and server_key in (str(server.get("id")), str(server.get("name"))):
                    target = server
                    break
            # 仅配置了一个服务且未指定 server_key 时默认使用该服务
            if target is None and len(servers) == 1 and not server_key:
                target = servers[0]
            if target is None:
                raise AIError(ERR_WORKFLOW_FAILED, f"MCP 工具节点未找到可用 MCP 服务：{server_key or '未指定'}")
            if not original_tool:
                raise AIError(ERR_WORKFLOW_FAILED, "MCP 工具节点未配置工具名称")
            client = MCPClient(
                name=str(target.get("name") or server_key or "mcp"),
                transport=str(target.get("transport") or target.get("trans") or "SSE"),
                endpoint=str(target.get("endpoint") or ""),
                auth_type=str(target.get("auth_type") or target.get("auth") or ""),
                secret=str(target.get("secret") or ""),
                timeout=8.0,
            )
            try:
                # 建立连接并调用 MCP 工具
                await client.connect()
                result = await client.call_tool(original_tool, params if isinstance(params, dict) else {})
                if result.get("isError"):
                    raise AIError(ERR_WORKFLOW_FAILED, str(result.get("text") or "MCP 工具返回错误"))
                return {
                    "tool": f"mcp:{target.get('name')}:{original_tool}",
                    "server": target.get("name"),
                    "result": {
                        "text": result.get("text"),
                        "structuredContent": result.get("structuredContent"),
                    },
                }
            except AIError:
                raise
            except Exception as exc:  # noqa: BLE001
                raise AIError(ERR_WORKFLOW_FAILED, f"MCP 工具调用失败：{exc}") from exc
            finally:
                # 无论成功失败都关闭 MCP 客户端
                await client.close()
        # 自定义工具：默认返回受控回显，可在二期接入真实工具注册表
        return {
            "tool": tool_name or "custom_tool",
            "result": {
                "message": _render_template(config.get("description") or "工具已执行", ctx),
                "params": params,
                "input": inputs,
            },
        }

    async def _wrap_node(self, node: Dict[str, Any], state: WFState) -> Dict[str, Any]:
        """包装单个节点的执行：事件推送、重试、错误处理/路由与状态合并。

        执行流程：
        1. 解析节点重试次数（retry/retryCount，默认 0）与错误路由目标（onErrorTarget/errorTarget）；
        2. 推送 node_start（status=running）tool 事件；
        3. 循环执行节点，失败时按次数重试并线性退避（0.3s * 次数，最长 2s）；
           若异常为 LangGraph 中断（GraphInterrupt 或类名含 Interrupt），直接向上抛出以挂起流程；
        4. 全部尝试失败：
           - 记录 failed 节点执行记录并推送 node_end(failed) 事件；
           - 若配置了错误路由目标且节点类型不是 condition，则写入 error_routes 并把错误输出
             作为该节点变量返回，由图的错误路由把流程导向错误处理节点；
           - 否则抛出 AIError（业务异常保留原错误码，其他异常包装为 60005）；
        5. 成功：
           - 记录 completed 节点执行记录并推送 node_end(completed) 事件；
           - 将节点输出写入 variables[node_id]，并把输出顶层键合并到变量表
             （已存在的键不覆盖，skill_prompt/matched_skills 始终覆盖）；
           - 合并 context 更新与 branch_target（条件节点路由依据）。

        参数：
            node: 节点定义。
            state: 当前工作流状态。

        返回：
            状态增量字典（variables/context/output/node_runs/branch_target/error_routes）。

        异常：
            AIError: 节点执行失败且未配置错误路由时抛出。
            GraphInterrupt: 人工审核节点触发的中断，向上传递由 LangGraph 挂起。
        """
        node_id = str(node.get("id"))
        node_type = str(node.get("type") or "llm").lower()
        label = node.get("label") or node_id
        config = node.get("config") or {}
        # 解析重试次数（非法值按 0 处理）
        try:
            retry = max(0, int(config.get("retry") or config.get("retryCount") or 0))
        except Exception:  # noqa: BLE001
            retry = 0
        # 错误路由目标节点 ID（节点失败时跳转）
        on_error = str(config.get("onErrorTarget") or config.get("errorTarget") or "").strip()
        started = time.perf_counter()
        # 推送节点开始事件
        await self.emit(
            "tool",
            {
                "name": "node_start",
                "node_id": node_id,
                "label": label,
                "node_type": node_type,
                "status": "running",
            },
        )
        output: Dict[str, Any] = {}
        updates: Dict[str, Any] = {}
        last_exc: Optional[BaseException] = None
        # 最多执行 retry + 1 次（首次执行 + 重试）
        for attempt in range(retry + 1):
            try:
                output, updates = await self._execute_node(node, state)
                last_exc = None
                break
            except Exception as exc:  # noqa: BLE001
                if (GraphInterrupt is not None and isinstance(exc, GraphInterrupt)) or "Interrupt" in exc.__class__.__name__:
                    # 人工审核节点触发 LangGraph 中断，交由检查点挂起流程，不能包装为普通错误
                    raise
                last_exc = exc
                if attempt < retry:
                    # 重试前线性退避：0.3s、0.6s、0.9s... 最长 2s
                    await asyncio.sleep(min(2.0, 0.3 * (attempt + 1)))
                    continue
                break

        if last_exc is not None:
            elapsed_ms = round((time.perf_counter() - started) * 1000, 2)
            # 区分业务异常（保留原错误码）与未知异常（包装为 60005）
            if isinstance(last_exc, AIError):
                error_code = last_exc.code
                error_msg = last_exc.message
                wrapped = last_exc
            else:
                logger.exception("workflow node %s failed", node_id)
                wrapped = AIError(ERR_WORKFLOW_FAILED, f"节点「{label}」执行失败：{last_exc}")
                error_code = wrapped.code
                error_msg = wrapped.message
            # 追加失败执行记录
            runs = list(state.get("node_runs") or [])
            runs.append(
                {
                    "node_id": node_id,
                    "label": label,
                    "node_type": node_type,
                    "status": "failed",
                    "elapsed_ms": elapsed_ms,
                    "input_count": 1,
                    "output_count": 0,
                    "error": error_msg,
                }
            )
            error_output = {"error": error_msg, "failed": True}
            # 推送节点结束事件（failed），携带错误码与错误输出
            await self.emit(
                "tool",
                {
                    "name": "node_end",
                    "node_id": node_id,
                    "label": label,
                    "node_type": node_type,
                    "status": "failed",
                    "elapsed_ms": elapsed_ms,
                    "error": {"code": error_code, "message": error_msg},
                    "output": error_output,
                },
            )
            # 配置了错误路由时：记录 error_routes 并返回错误输出，由路由函数导向错误处理节点
            if on_error and on_error in self.node_map and node_type != "condition":
                variables = dict(state.get("variables") or {})
                variables[node_id] = error_output
                error_routes = dict(state.get("error_routes") or {})
                error_routes[node_id] = on_error
                return {
                    "variables": variables,
                    "context": state.get("context") or [],
                    "output": state.get("output") or {},
                    "node_runs": runs,
                    "error_routes": error_routes,
                }
            # 无错误路由：把执行记录写回状态后向上抛出，终止工作流
            state["node_runs"] = runs
            raise wrapped from (last_exc if isinstance(last_exc, Exception) else None)

        elapsed_ms = round((time.perf_counter() - started) * 1000, 2)
        # 追加成功执行记录
        runs = list(state.get("node_runs") or [])
        runs.append(
            {
                "node_id": node_id,
                "label": label,
                "node_type": node_type,
                "status": "completed",
                "elapsed_ms": elapsed_ms,
                "input_count": 1,
                "output_count": _count_records(output),
            }
        )
        # 推送节点结束事件（completed），携带输出与输出记录数
        await self.emit(
            "tool",
            {
                "name": "node_end",
                "node_id": node_id,
                "label": label,
                "node_type": node_type,
                "status": "completed",
                "elapsed_ms": elapsed_ms,
                "output_count": _count_records(output),
                "output": output,
            },
        )

        # 合并变量：按节点 ID 保存输出，并把输出顶层键展开到变量表供模板引用
        variables = dict(state.get("variables") or {})
        variables[node_id] = output
        if isinstance(output, dict):
            for key, value in output.items():
                if key not in variables or key in ("skill_prompt", "matched_skills"):
                    variables[key] = value
        context_list = updates.get("context", state.get("context") or [])
        result: Dict[str, Any] = {
            "variables": variables,
            "context": context_list,
            "output": output if node_type == "end" else (state.get("output") or {}),
            "node_runs": runs,
        }
        if node_type == "end":
            result["output"] = output
        # 条件节点写回分支目标，供条件路由函数决定下一节点
        if "branch_target" in updates:
            result["branch_target"] = updates["branch_target"]
        elif node_type == "condition":
            result["branch_target"] = updates.get("branch_target", "")
        return result

    def _build_graph(self):
        """将工作流定义编译为 LangGraph 可执行图。

        构建步骤：
        1. 校验 LangGraph 依赖与节点非空；
        2. 为每个节点注册包装后的执行函数；
        3. 统计出边与入边，过滤掉指向不存在节点的连线；
        4. 确定开始节点（优先 type=start，其次入度为 0 的节点），连接 START；
        5. 按节点类型连接边：
           - end 节点：连接 END；
           - condition/branch 节点：收集分支目标、默认目标与出边目标作为候选，
             使用条件边 + branch_router 根据状态中的 branch_target 选择下一节点
             （不在候选中时回退到首个候选目标）；
           - 其他节点：若配置了错误路由目标，则使用条件边 + error_router：
             状态 error_routes 中该节点映射到错误目标时走错误目标，否则走默认正常目标；
             无错误路由时按出边连接，无出边则直接连接 END；
        6. 使用全局内存检查点编译图，支持人工审核中断后的恢复。

        返回：
            编译后的 LangGraph 图对象。

        异常：
            AIError: LangGraph 未安装、节点为空、缺少开始节点、条件节点缺少目标连线（均为 60005）。
        """
        if StateGraph is None or _CHECKPOINTER is None:
            raise AIError(ERR_WORKFLOW_FAILED, "LangGraph 运行时未安装，无法执行工作流")
        if not self.nodes:
            raise AIError(ERR_WORKFLOW_FAILED, "工作流定义为空，至少需要一个开始节点")

        graph = StateGraph(WFState)
        # 注册所有节点，每个节点执行函数由 _make_node_fn 包装
        for node in self.nodes:
            node_id = str(node.get("id"))
            graph.add_node(node_id, self._make_node_fn(node))

        # 整理出边与入边（忽略指向不存在节点的脏连线）
        outgoing: Dict[str, List[Dict[str, Any]]] = {}
        incoming: Dict[str, int] = {str(n.get("id")): 0 for n in self.nodes}
        for edge in self.edges:
            source = str(edge.get("source"))
            target = str(edge.get("target"))
            if source not in self.node_map or target not in self.node_map:
                continue
            outgoing.setdefault(source, []).append(edge)
            incoming[target] = incoming.get(target, 0) + 1

        # 选择开始节点：优先 type=start；否则选入度为 0 的节点
        start_node = next((n for n in self.nodes if str(n.get("type")).lower() == "start"), None)
        if start_node is None:
            start_node = next((n for n in self.nodes if incoming.get(str(n.get("id")), 0) == 0), None)
        if start_node is None:
            raise AIError(ERR_WORKFLOW_FAILED, "工作流缺少开始节点")
        graph.add_edge(START, str(start_node.get("id")))

        # 逐个节点连接出边/条件边
        for node in self.nodes:
            node_id = str(node.get("id"))
            node_type = str(node.get("type") or "").lower()
            if node_type == "end":
                # 结束节点直接连到图的 END
                graph.add_edge(node_id, END)
                continue
            edges = outgoing.get(node_id, [])
            if node_type in ("condition", "branch"):
                # 条件分支：收集所有可能目标（分支 target、默认目标、出边目标）
                config = node.get("config") or {}
                branches = config.get("branches") or []
                targets: List[str] = []
                for branch in branches:
                    if isinstance(branch, dict):
                        tgt = str(branch.get("target") or "")
                        if tgt in self.node_map and tgt not in targets:
                            targets.append(tgt)
                default_target = str(config.get("defaultTarget") or config.get("default") or "")
                if default_target in self.node_map and default_target not in targets:
                    targets.append(default_target)
                for edge in edges:
                    tgt = str(edge.get("target"))
                    if tgt in self.node_map and tgt not in targets:
                        targets.append(tgt)
                if not targets:
                    raise AIError(ERR_WORKFLOW_FAILED, f"条件分支节点「{node.get('label') or node_id}」缺少目标连线")
                mapping = {t: t for t in targets}
                default_target_id = targets[0]

                def branch_router(state: WFState, _targets=targets, _default=default_target_id) -> str:
                    """条件路由函数：读取状态中的 branch_target，不在候选目标中时回退默认目标。"""
                    target = state.get("branch_target") or ""
                    if target in _targets:
                        return target
                    return _default

                graph.add_conditional_edges(node_id, branch_router, mapping)
            else:
                config = node.get("config") or {}
                on_error = str(config.get("onErrorTarget") or config.get("errorTarget") or "").strip()
                normal_targets = [
                    str(edge.get("target")) for edge in edges if str(edge.get("target")) in self.node_map
                ]
                if on_error in self.node_map and node_type != "end":
                    # 配置了错误路由：以条件边在“正常目标”与“错误目标”之间选择
                    mapping: Dict[str, Any] = {t: t for t in normal_targets}
                    if not mapping:
                        mapping["__end__"] = END
                    if on_error not in mapping:
                        mapping[on_error] = on_error
                    default_key = normal_targets[0] if normal_targets else "__end__"

                    def error_router(
                        state: WFState,
                        _node: str = node_id,
                        _mapping: Dict[str, Any] = mapping,
                        _on_error: str = on_error,
                        _default: str = default_key,
                    ) -> str:
                        """错误路由函数：状态 error_routes 中该节点指向错误目标时走错误目标，否则默认正常目标。"""
                        route = (state.get("error_routes") or {}).get(_node) or ""
                        if route == _on_error and _on_error in _mapping:
                            return _on_error
                        return _default

                    graph.add_conditional_edges(node_id, error_router, mapping)
                elif edges:
                    # 普通多出边：逐条连接（LangGraph 会并行调度或按序汇聚）
                    for edge in edges:
                        graph.add_edge(node_id, str(edge.get("target")))
                else:
                    # 无出边且无错误路由：直接结束
                    graph.add_edge(node_id, END)

        return graph.compile(checkpointer=_CHECKPOINTER)

    def _make_node_fn(self, node: Dict[str, Any]):
        """为指定节点生成 LangGraph 节点执行函数。

        参数：
            node: 节点定义。

        返回：
            异步节点函数 ``node_fn(state) -> 状态增量``，内部委托 ``_wrap_node``。
        """

        async def node_fn(state: WFState) -> Dict[str, Any]:
            """LangGraph 节点回调：执行包装后的节点逻辑并返回状态增量。"""
            return await self._wrap_node(node, state)

        return node_fn

    async def execute(
        self,
        inputs: Optional[Dict[str, Any]],
        resume_decision: Optional[Dict[str, Any]],
        thread_id: str,
    ) -> Dict[str, Any]:
        """执行工作流（首次运行或从人工审核检查点恢复）。

        参数：
            inputs: 工作流输入字典；恢复运行时可为 None。
            resume_decision: 审核决策；非 None 表示从 thread_id 对应检查点恢复运行，
                会通过 ``Command(resume=resume_decision)`` 注入人工审核节点的 interrupt 返回值。
            thread_id: 线程 ID，用于关联 LangGraph 检查点（同一 thread 才能恢复挂起的流程）。

        返回：
            图执行结束后的状态字典（可能包含 ``__interrupt__`` 表示流程挂起等待审核）。

        异常：
            AIError: LangGraph 未安装或 Command 不可用（60005）。
        """
        graph = self._build_graph()
        # 线程 ID 绑定检查点；recursion_limit=50 限制图的最大递归步数
        checkpoint_id = json.dumps([self.tenant_id, thread_id]) if self.managed else thread_id
        config = {"configurable": {"thread_id": checkpoint_id}, "recursion_limit": 50}

        async def pending_interrupts() -> list:
            snapshot = await graph.aget_state(config)
            return [item for task in snapshot.tasks for item in task.interrupts]

        if resume_decision is not None:
            # 恢复模式：用 Command(resume=...) 唤醒挂起的人工审核节点
            if Command is None:
                raise AIError(ERR_WORKFLOW_FAILED, "LangGraph Command 不可用，无法恢复运行")
            if not await pending_interrupts():
                raise AIError(ERR_WORKFLOW_FAILED, "未找到可恢复的审核检查点，请检查租户和运行状态。")
            result = await graph.ainvoke(Command(resume=resume_decision), config)
        else:
            # 首次运行：预处理输入与全局 Skills 匹配
            input_map = dict(inputs or {})
            initial_variables = dict(input_map)
            # 判断工作流是否包含自主智能体节点（这些节点自身会匹配 Skills 并推送 skill 事件）
            has_auto_node = any(
                str(n.get("type") or "").lower() in ("agent_auto", "tool_agent", "autonomous", "auto_agent")
                for n in self.nodes
            )
            skills = input_map.get("skills")
            if isinstance(skills, list) and skills:
                question = str(input_map.get("question") or input_map.get("query") or "")
                matched = match_skills(question, skills)
                if matched:
                    public_matched = [
                        {
                            k: m.get(k)
                            for k in (
                                "id",
                                "name",
                                "trigger",
                                "tools",
                                "promptPreview",
                                "effect",
                                "score",
                                "rank",
                                "matchedBy",
                            )
                        }
                        for m in matched
                    ]
                    # 无自主智能体节点时由工作流入口统一推送 skill 事件；否则由智能体节点内部推送
                    if not has_auto_node:
                        await self.emit("skill", {"skills": public_matched})
                    # 拼接命中 Skills 提示词并写入初始变量，供 LLM/Skill 节点使用
                    prompt = "\n\n".join(
                        f"【{m.get('name')}】\n{m.get('prompt')}" for m in matched if m.get("prompt")
                    )
                    initial_variables["skill_prompt"] = prompt
                    initial_variables["matched_skills"] = public_matched
            initial: WFState = {
                "inputs": input_map,
                "variables": initial_variables,
                "context": [],
                "output": {},
                "node_runs": [],
                "branch_target": "",
                "error_routes": {},
            }
            result = await graph.ainvoke(initial, config)
        result = dict(result)
        # LangGraph 0.3 的 ainvoke 可能只返回挂起前的状态，审核信号保存在检查点中。
        if not result.get("__interrupt__") and any(
            str(node.get("type") or "").lower() in ("human", "approval", "review") for node in self.nodes
        ):
            interrupts = await pending_interrupts()
            if interrupts:
                result["__interrupt__"] = interrupts
        return result


def _serialize_interrupt(result: Dict[str, Any]) -> Any:
    """提取并序列化 LangGraph 中断信息。

    参数：
        result: 图执行结果字典，可能包含 ``__interrupt__`` 字段。

    返回：
        无中断时返回 None；否则返回首个中断的 value（字典直接返回，
        非字典包装为 ``{"value": ...}``），解析异常时返回 ``{"value": 字符串}``。
    """
    interrupts = result.get("__interrupt__")
    if not interrupts:
        return None
    try:
        first = interrupts[0]
        # LangGraph 中断对象通常带 value 属性，非对象时直接取原值
        value = getattr(first, "value", first)
        if isinstance(value, dict):
            return value
        return {"value": value}
    except Exception:  # noqa: BLE001
        return {"value": str(interrupts)}


async def workflow_stream(
    definition: Dict[str, Any],
    inputs: Optional[Dict[str, Any]] = None,
    resume_decision: Optional[Dict[str, Any]] = None,
    thread_id: Optional[str] = None,
    run_id: Optional[str] = None,
    trace_id: Optional[str] = None,
    timeout_sec: Optional[int] = None,
    managed_approved: bool = False,
    tenant_id: str = "",
    caller: Optional[Dict[str, str]] = None,
):
    """执行工作流并以 SSE 推送 start / delta / tool / end / error。

    实现采用“后台生产者任务 + 异步队列”桥接模式：
    - 后台任务运行工作流并通过 ``emit`` 将事件写入队列；
    - 当前异步生成器从队列读取事件并转换为 SSE 字典逐个产出；
    - 队列中的 ``None`` 作为结束哨兵，表示后台任务已结束。

    参数：
        definition: 工作流定义（nodes/edges）。
        inputs: 工作流输入；恢复运行时为 None。
        resume_decision: 人工审核恢复决策；非 None 表示恢复模式。
        thread_id: 线程 ID（用于检查点）；为空时自动生成 ``wf-xxxx``。
        run_id: 运行 ID；为空时自动生成 ``RUN-时间戳``。
        trace_id: 链路追踪 ID。
        timeout_sec: 整体执行超时时间（秒）；> 0 时生效，超时抛出 60005 错误事件。

    产出：
        SSE 事件字典：
        - start：run_id、thread_id、trace_id、mode（run/resume）；
        - delta：节点流式文本增量；
        - tool：节点开始/结束、工具调用、人工审核等待等事件；
        - skill：Skills 命中事件（如有）；
        - end：status=completed（含 output/node_runs/variables）或
          status=pending_approval（含 interrupt/node_runs/variables）；
        - error：业务错误码与信息（含 run_id/thread_id）。

    异常：
        无（错误统一以 error 事件返回）。
    """
    queue: asyncio.Queue = asyncio.Queue()
    # 未传入 thread_id/run_id 时自动生成，保证每次运行可追踪
    actual_thread = thread_id or f"wf-{uuid.uuid4().hex[:12]}"
    actual_run = run_id or f"RUN-{int(time.time() * 1000)}"

    async def emit(event: str, data: Dict[str, Any]) -> None:
        """事件发射回调：将 (事件名, 数据) 放入队列，由 SSE 生成器消费。"""
        await queue.put((event, data))

    runner = WorkflowRunner(definition, emit, managed_approved=managed_approved, tenant_id=tenant_id, caller=caller)

    async def producer() -> None:
        """后台生产者任务：执行工作流并将 start / end / error 事件写入队列。"""
        try:
            # 推送开始事件，标明本次是首次运行还是人工审核恢复
            await emit(
                "start",
                {
                    "run_id": actual_run,
                    "thread_id": actual_thread,
                    "trace_id": trace_id,
                    "mode": "resume" if resume_decision is not None else "run",
                },
            )
            # 配置了正数超时时间时，用 asyncio.wait_for 包裹整体执行
            if timeout_sec and int(timeout_sec) > 0:
                try:
                    result = await asyncio.wait_for(
                        runner.execute(inputs, resume_decision, actual_thread),
                        timeout=float(timeout_sec),
                    )
                except asyncio.TimeoutError as exc:
                    raise AIError(
                        ERR_WORKFLOW_FAILED,
                        f"工作流执行超时（超过 {int(timeout_sec)} 秒）",
                    ) from exc
            else:
                result = await runner.execute(inputs, resume_decision, actual_thread)
            interrupts = result.get("__interrupt__")
            if interrupts:
                # 存在人工审核中断：输出 pending_approval，前端需携带 thread_id 调用 /resume 恢复
                payload = _serialize_interrupt(result)
                await emit(
                    "end",
                    {
                        "run_id": actual_run,
                        "thread_id": actual_thread,
                        "status": "pending_approval",
                        "interrupt": payload,
                        "node_runs": result.get("node_runs") or [],
                        "variables": result.get("variables") or {},
                    },
                )
            else:
                # 正常完成：输出最终结果、节点执行记录与变量
                await emit(
                    "end",
                    {
                        "run_id": actual_run,
                        "thread_id": actual_thread,
                        "status": "completed",
                        "output": result.get("output") or {},
                        "node_runs": result.get("node_runs") or [],
                        "variables": result.get("variables") or {},
                    },
                )
        except AIError as exc:
            # 业务异常：携带业务错误码输出 error 事件
            await emit(
                "error",
                {
                    "code": exc.code,
                    "message": exc.message,
                    "run_id": actual_run,
                    "thread_id": actual_thread,
                },
            )
        except Exception as exc:  # noqa: BLE001
            # 未预期异常：记录堆栈并以 60005 输出 error 事件
            logger.exception("workflow execution failed")
            await emit(
                "error",
                {
                    "code": ERR_WORKFLOW_FAILED,
                    "message": f"工作流执行失败：{exc}",
                    "run_id": actual_run,
                    "thread_id": actual_thread,
                },
            )
        finally:
            # 无论成功失败都写入结束哨兵，通知消费端退出循环
            await queue.put(None)

    task = asyncio.create_task(producer())
    while True:
        item = await queue.get()
        if item is None:
            break
        event, data = item
        yield sse_event(event, data)
    # 等待后台任务结束，确保异常已被消费
    await task


async def _noop_emit(event: str, data: Dict[str, Any]) -> None:
    """预览模式下的事件发射占位回调：忽略所有事件。"""
    return None


async def preview_llm_node(
    definition: Dict[str, Any],
    node_id: str,
    inputs: Optional[Dict[str, Any]] = None,
    *, managed_approved: bool = False, tenant_id: str = "",
    caller: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    """预览指定 LLM 节点的最终输入（不调用大模型、不产生外部写操作）。

    处理流程：
    1. 校验目标节点存在且为 LLM 节点（llm / agent / chatflow）；
    2. 复现 execute 的初始变量与全局 Skills 匹配；
    3. 按拓扑序执行目标节点的只读上游节点（start / kb / ontology / skill / condition），
       得到真实的知识库召回、本体匹配与 Skill 注入结果；其他类型上游节点跳过并写入 warnings；
    4. 复用 ``_build_llm_request`` 生成与真实执行一致的 messages、上下文来源与模型解析信息。

    参数：
        definition: 工作流定义（nodes / edges）。
        node_id: 目标 LLM 节点 ID。
        inputs: 预览输入（至少包含 question，可带 model / skills / embedding_config 等）。

    返回：
        包含 system / user / messages / model / modelSource / modelConfigResolved /
        contextSources / contextCounts / warnings 的预览结果。

    异常：
        AIError: 节点不存在或不是 LLM 节点（60005）。
    """
    runner = WorkflowRunner(definition, _noop_emit, managed_approved=managed_approved, tenant_id=tenant_id, caller=caller)
    target = runner.node_map.get(str(node_id))
    if not target:
        raise AIError(ERR_WORKFLOW_FAILED, f"节点不存在：{node_id}")
    target_type = str(target.get("type") or "").lower()
    if target_type not in ("llm", "agent", "chatflow"):
        raise AIError(ERR_WORKFLOW_FAILED, "Prompt 预览仅支持大模型（llm）节点")

    input_map = dict(inputs or {})
    variables = dict(input_map)
    warnings: List[str] = []
    # 全局 Skills 匹配（与 execute 保持一致，但不推送事件）
    skills = input_map.get("skills")
    if isinstance(skills, list) and skills:
        question = str(input_map.get("question") or input_map.get("query") or "")
        matched = match_skills(question, skills)
        if matched:
            prompt = "\n\n".join(f"【{m.get('name')}】\n{m.get('prompt')}" for m in matched if m.get("prompt"))
            variables["skill_prompt"] = prompt
            variables["matched_skills"] = [
                {
                    k: m.get(k)
                    for k in (
                        "id",
                        "name",
                        "trigger",
                        "tools",
                        "promptPreview",
                        "effect",
                        "score",
                        "rank",
                        "matchedBy",
                    )
                }
                for m in matched
            ]
    state: WFState = {
        "inputs": input_map,
        "variables": variables,
        "context": [],
        "output": {},
        "node_runs": [],
        "branch_target": "",
        "error_routes": {},
    }

    # 仅执行只读、无副作用的上游节点，用于得到真实的上下文数据
    executable = {
        "start",
        "kb",
        "knowledge",
        "retrieval",
        "ontology",
        "sparql",
        "skill",
        "skills",
        "condition",
        "branch",
    }
    for aid in runner._ancestor_ids(str(node_id)):
        anode = runner.node_map.get(aid) or {}
        atype = str(anode.get("type") or "").lower()
        if atype not in executable:
            warnings.append(f"上游节点「{anode.get('label') or aid}」（{atype}）未在预览中执行")
            continue
        try:
            output, updates = await runner._execute_node(anode, state)
        except Exception as exc:  # noqa: BLE001
            warnings.append(f"上游节点「{anode.get('label') or aid}」执行失败：{exc}")
            continue
        # 与 _wrap_node 保持一致的变量合并规则
        cur_vars = dict(state.get("variables") or {})
        cur_vars[aid] = output
        if isinstance(output, dict):
            for key, value in output.items():
                if key not in cur_vars or key in ("skill_prompt", "matched_skills"):
                    cur_vars[key] = value
        state["variables"] = cur_vars
        if "context" in updates:
            state["context"] = updates.get("context") or []

    req = runner._build_llm_request(target, state)
    ontology_count = sum(b.get("count", 0) for b in req["blocks"] if b.get("nodeType") == "ontology")
    kb_count = sum(b.get("count", 0) for b in req["blocks"] if b.get("nodeType") == "kb")
    skill_count = sum(
        s.get("count", 0)
        for s in req["contextSources"]
        if s.get("nodeType") == "skill" and s.get("enabled")
    )
    return {
        "nodeId": req["nodeId"],
        "nodeLabel": req["nodeLabel"],
        "system": req["system"],
        "user": req["user"],
        "messages": req["messages"],
        "model": req["resolvedModel"],
        "modelSource": req["modelSource"],
        "modelConfigResolved": req["modelConfigResolved"],
        "temperature": req["temperature"],
        "maxTokens": req["maxTokens"],
        "contextSources": req["contextSources"],
        "contextCounts": {"ontology": ontology_count, "kb": kb_count, "skill": skill_count},
        "warnings": warnings + req["warnings"],
    }


def workflow_sse_response(**kwargs: Any) -> EventSourceResponse:
    """构造工作流 SSE 响应对象。

    参数：
        **kwargs: 透传给 ``workflow_stream`` 的参数（definition、inputs、resume_decision、
            thread_id、run_id、trace_id、timeout_sec）。

    返回：
        ``EventSourceResponse``，心跳间隔 15 秒。
    """
    return EventSourceResponse(workflow_stream(**kwargs), ping=15)
