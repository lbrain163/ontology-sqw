"""AI 对话与知识服务路由模块。

职责：
- 定义前缀为 ``/api/ai`` 的 HTTP 接口，覆盖：
  - 知识库向量索引与删除（``/kb/index``、``/kb/delete``）；
  - 流式对话（``/chat``，SSE）；
  - 文本向量化（``/embed``）、向量召回（``/recall``）；
  - RAG 知识库问答（``/rag/ask``，SSE）；
  - 本体建模建议（``/ontology/suggest``）、知识抽取（``/extract``）；
  - 业务智能体对话（``/agent/chat``，SSE，委托 agent_runtime）；
  - Skill 触发匹配测试（``/skills/test-match``）；
  - MCP 连接测试与工具发现（``/mcp/test``、``/mcp/tools``）；
  - 模型市场连通性测试（``/models/test``）；
  - 设备告警智能研判（``/alarm/judge``）。

主要流程：
- 非流式接口直接返回统一 JSON（``code=0`` 表示成功，非 0 为业务错误码）；
- 流式接口使用 ``EventSourceResponse`` 推送 start / delta / tool / end / error（智能体另有 skill）事件；
- 向量化/召回依赖 Embedding 模型与 pgvector；知识检索、工单等由 agent_runtime 调后端接口完成。

与其他模块/后端/数据库的关系：
- 模型：``llm.py``（流式/非流式对话、Embedding、JSON 解析）；
- 向量库：``vector_store.py``（pgvector 表 kb_chunk_vector）；
- 智能体：``agent_runtime.py``；MCP：``mcp_client.py``；
- 后端：智能体内置工具经 agent_runtime 调用后端内部接口。
"""

import json
import logging
import time
from typing import Any, AsyncIterator, Dict, List, Optional

from fastapi import APIRouter
from pydantic import BaseModel, Field
from sse_starlette.sse import EventSourceResponse

from ..config import settings
from ..errors import (
    AIError,
    ERR_EMBEDDING_NOT_CONFIGURED,
    ERR_EXTRACT_FAILED,
    ERR_LLM_NOT_CONFIGURED,
    ERR_MODEL_CALL_FAILED,
    ERR_SANDBOX_RESTRICTED,
)
from ..llm import (
    complete_chat,
    embed_texts,
    embedding_available,
    llm_available,
    parse_json_object,
    stream_chat,
    stream_chat_events,
)
from ..agent_runtime import run_agent_stream
from ..mcp_client import test_mcp_server
from ..schemas import (
    AgentChatRequest,
    AlarmJudgeRequest,
    ChatRequest,
    EmbedRequest,
    ExtractRequest,
    McpTestRequest,
    ModelTestRequest,
    OntologySuggestRequest,
    RagAskRequest,
    RecallRequest,
    SkillTestRequest,
)
from ..skill_matcher import evaluate_skills
from ..sse import error_event, sse_event
from .. import managed_qa, vector_store

# 路由实例：统一前缀 /api/ai，Swagger 标签 ai
router = APIRouter(prefix="/api/ai", tags=["ai"])
logger = logging.getLogger("ai-service.chat")


class KbIndexRequest(BaseModel):
    """知识切片向量索引请求体。

    字段：
        tenant_id: 租户标识，默认 default。
        space_id: 知识空间 ID。
        doc_id: 文档 ID（整文档替换维度）。
        chunks: 切片列表，每项可包含 chunk_id、chunk_index、content。
        embedding_config: 可选向量模型配置。
        managed_approved: 公开沙箱仅处理由后端确认授权的文档。
        trace_id: 链路追踪 ID，可选。
    """

    tenant_id: str = "default"
    space_id: int
    doc_id: int
    chunks: List[Dict[str, Any]] = Field(default_factory=list)
    managed_approved: bool = Field(default=False, strict=True)
    embedding_config: Optional[Dict[str, Any]] = None
    trace_id: Optional[str] = None


class KbDeleteRequest(BaseModel):
    """知识向量删除请求体。

    字段：
        tenant_id: 租户标识，默认 default。
        doc_id: 按文档删除时提供。
        space_id: 按知识空间删除时提供（doc_id 优先）。
    """

    tenant_id: str = "default"
    doc_id: Optional[int] = None
    space_id: Optional[int] = None


@router.post("/kb/index")
async def kb_index(req: KbIndexRequest):
    """知识切片向量化并写入 pgvector（整文档替换，幂等）。

    流程：
    1. 校验 Embedding 是否可用，不可用直接返回 60002；
    2. 切片列表为空时删除该文档旧向量并返回 count=0；
    3. 批量调用 Embedding 得到各切片向量；
    4. 组装 (chunk_id, chunk_index, content, vector) 行并整文档替换写入 pgvector；
    5. 返回写入条数与向量维度。

    参数：
        req: 索引请求体。

    返回：
        成功：``{"code": 0, "count": 写入条数, "dim": 向量维度}``；
        失败：``{"code": 错误码, "message": 错误信息, "count": 0}``。
    """
    managed = settings.managed_qa_configured
    if managed and not req.managed_approved:
        return {"code": ERR_SANDBOX_RESTRICTED, "message": "请由管理员确认文档可用于模型索引。", "count": 0}
    if not managed and not embedding_available(req.embedding_config):
        return {
            "code": ERR_EMBEDDING_NOT_CONFIGURED,
            "message": "未配置 Embedding 服务，无法完成切片向量化",
            "count": 0,
        }
    try:
        items = req.chunks or []
        # 空切片列表视为清空该文档向量
        if not items:
            vector_store.delete_doc_vectors(req.tenant_id, req.doc_id)
            return {"code": 0, "count": 0}
        # 提取切片文本并批量向量化（顺序与 items 一一对应）
        contents = [str(c.get("content") or "") for c in items]
        if managed:
            vectors = await managed_qa.embed(contents)
        else:
            vectors = await embed_texts(contents, embedding_config=req.embedding_config)
        rows = []
        for idx, chunk in enumerate(items):
            rows.append(
                (
                    chunk.get("chunk_id"),
                    # 未显式提供 chunk_index 时使用列表序号
                    int(chunk.get("chunk_index", idx)),
                    str(chunk.get("content") or ""),
                    vectors[idx],
                )
            )
        count = vector_store.upsert_doc_vectors(
            tenant_id=req.tenant_id,
            space_id=req.space_id,
            doc_id=req.doc_id,
            items=rows,
            managed_qa=managed,
        )
        return {"code": 0, "count": count, "dim": len(vectors[0]) if vectors else 0}
    except AIError as exc:
        return {"code": exc.code, "message": exc.message, "count": 0}
    except Exception as exc:  # noqa: BLE001
        if managed:
            logger.warning("managed indexing failed (%s)", type(exc).__name__)
            return {"code": ERR_MODEL_CALL_FAILED, "message": "知识切片索引失败，请联系管理员。", "count": 0}
        logger.exception("kb index failed")
        return {"code": ERR_MODEL_CALL_FAILED, "message": f"知识切片向量化失败：{exc}", "count": 0}


@router.post("/kb/delete")
async def kb_delete(req: KbDeleteRequest):
    """删除知识库向量数据。

    优先按 doc_id 删除文档向量；若未提供 doc_id 且提供 space_id，则按知识空间删除。

    参数：
        req: 删除请求体。

    返回：
        成功返回 ``{"code": 0}``；失败返回 code=50000 与错误信息。
    """
    try:
        if req.doc_id is not None:
            vector_store.delete_doc_vectors(req.tenant_id, req.doc_id)
        elif req.space_id is not None:
            vector_store.delete_space_vectors(req.tenant_id, req.space_id)
        return {"code": 0}
    except Exception as exc:  # noqa: BLE001
        logger.exception("kb delete failed")
        return {"code": 50000, "message": f"删除向量失败：{exc}"}


@router.post("/chat")
async def chat(req: ChatRequest):
    """普通流式对话接口（SSE）。

    流程：
    1. 生成或复用 trace_id；
    2. 组装消息：优先使用 req.messages；否则用 req.prompt 构造 user 消息；均为空时默认发送“你好”；
    3. 流式生成器先发送 start 事件，再校验 LLM 配置（未配置则发送 error 事件并结束）；
    4. 调用 ``stream_chat`` 逐段产出 delta 事件，结束后发送 end 事件（含完整内容、模型与 trace_id）；
    5. 异常时发送 error 事件（业务错误码或 60003）。

    参数：
        req: 对话请求体。

    返回：
        ``EventSourceResponse``，心跳间隔 15 秒。
    """
    trace_id = req.trace_id or f"ai-{int(time.time() * 1000)}"
    managed = settings.managed_qa_configured and req.managed_approved
    model = managed_qa.MODEL if managed else req.model or settings.llm_model
    messages: List[Dict[str, str]] = []
    if req.messages:
        messages = [{"role": m.role, "content": m.content} for m in req.messages]
    elif req.prompt:
        messages = [{"role": "user", "content": req.prompt}]
    if not messages:
        messages = [{"role": "user", "content": "你好"}]

    async def gen() -> AsyncIterator[Dict[str, str]]:
        """SSE 事件生成器：start → delta* → end / error。"""
        # 首个事件：告知前端追踪 ID 与当前默认模型
        yield sse_event("start", {"trace_id": trace_id, "model": model})
        if settings.sqw_public_sandbox and not managed:
            yield error_event(ERR_SANDBOX_RESTRICTED, "当前环境未启用受控对话。")
            return
        if not managed and not settings.llm_configured:
            yield error_event(
                ERR_LLM_NOT_CONFIGURED,
                "未配置大模型服务，请设置 LLM_BASE_URL、LLM_API_KEY 与 LLM_MODEL",
            )
            return
        full: List[str] = []
        reasoning_parts: List[str] = []
        try:
            if managed:
                events = managed_qa.chat_events(messages, purpose="chat")
            else:
                events = stream_chat_events(
                    messages, temperature=req.temperature, max_tokens=req.max_tokens, model=req.model,
                )
            async for ev in events:
                if ev.get("type") == "reasoning":
                    # 思考过程增量：单独以 reasoning 事件推送
                    reasoning_delta = ev.get("content") or ""
                    if reasoning_delta:
                        reasoning_parts.append(reasoning_delta)
                        yield sse_event("reasoning", {"content": reasoning_delta})
                    continue
                delta = ev.get("content") or ""
                full.append(delta)
                # 每个文本增量作为一个 delta 事件推送
                yield sse_event("delta", {"content": delta})
            # 结束事件：汇总完整文本、思考过程与模型信息
            yield sse_event(
                "end",
                {
                    "content": "".join(full),
                    "reasoning": "".join(reasoning_parts),
                    "model": model,
                    "trace_id": trace_id,
                },
            )
        except AIError as exc:
            yield error_event(exc.code, exc.message)
        except Exception as exc:  # noqa: BLE001
            logger.exception("chat stream error")
            yield error_event(ERR_MODEL_CALL_FAILED, f"大模型调用失败：{exc}")

    return EventSourceResponse(gen(), ping=15)


@router.post("/embed")
async def embed(req: EmbedRequest):
    """文本向量化接口。

    参数：
        req: 向量化请求体（texts、model、embedding_config）。

    返回：
        成功：``{"code": 0, "model": 模型名, "dim": 向量维度, "embeddings": 向量列表}``；
        失败：``{"code": 错误码, "message": 错误信息}``。
    """
    if not embedding_available(req.embedding_config):
        return {
            "code": ERR_EMBEDDING_NOT_CONFIGURED,
            "message": "未配置 Embedding 服务，请设置 EMBEDDING_API_KEY（或 LLM_API_KEY）",
        }
    try:
        vectors = await embed_texts(req.texts, embedding_config=req.embedding_config)
        return {
            "code": 0,
            "model": req.model or settings.embedding_model,
            "dim": len(vectors[0]) if vectors else settings.embedding_dim,
            "embeddings": vectors,
        }
    except AIError as exc:
        return {"code": exc.code, "message": exc.message}


@router.post("/recall")
async def recall(req: RecallRequest):
    """向量召回接口：将查询文本向量化后在 pgvector 中检索相似切片。

    参数：
        req: 召回请求体（query、space_ids、top_k、threshold、tenant_id 等）。

    返回：
        成功：``{"code": 0, "hits": 命中列表, "top_k": ..., "threshold": ...}``；
        失败：``{"code": 错误码, "message": 错误信息, "hits": []}``。
    """
    managed = settings.managed_qa_configured
    if managed and not req.managed_approved:
        return {"code": ERR_SANDBOX_RESTRICTED, "message": "公开演示环境未开放此场景的向量召回。", "hits": []}
    if not managed and not embedding_available(req.embedding_config):
        return {
            "code": ERR_EMBEDDING_NOT_CONFIGURED,
            "message": "未配置 Embedding 服务，无法执行向量召回",
            "hits": [],
        }
    try:
        if managed:
            hits = await managed_qa.retrieve(req)
            return {"code": 0, "hits": hits, **managed_qa.search_options(req)}
        # 仅对查询文本向量化，取第一个向量用于 pgvector 相似度检索
        vectors = await embed_texts([req.query], embedding_config=req.embedding_config)
        hits = vector_store.search(
            tenant_id=req.tenant_id,
            query_embedding=vectors[0],
            space_ids=req.space_ids,
            top_k=req.top_k,
            threshold=req.threshold,
        )
        return {"code": 0, "hits": hits, "top_k": req.top_k, "threshold": req.threshold}
    except AIError as exc:
        return {"code": exc.code, "message": exc.message, "hits": []}
    except Exception as exc:  # noqa: BLE001
        if managed:
            logger.warning("managed recall failed (%s)", type(exc).__name__)
            return {"code": ERR_MODEL_CALL_FAILED, "message": "知识库检索失败，请稍后再试。", "hits": []}
        logger.exception("recall failed")
        return {"code": ERR_MODEL_CALL_FAILED, "message": f"向量召回失败：{exc}", "hits": []}


@router.post("/rag/ask")
async def rag_ask(req: RagAskRequest):
    """RAG 知识库问答接口（SSE）。

    流程：
    1. 发送 start 事件；检查公开演示限制与模型配置，不可用则发送 error 事件；
    2. 发送 tool(retrieval, running) 事件，向量化问题并检索 pgvector；
    3. 生成引用列表（citations：文档/切片/空间/得分/摘要），发送 tool(retrieval, completed) 事件；
    4. 将命中片段拼接为带编号的参考资料，结合系统提示词、最近 6 条历史与用户问题组装消息；
    5. 流式调用 LLM 推送 delta 事件，最后发送 end 事件（含完整内容与 citations）。

    参数：
        req: RAG 问答请求体。

    返回：
        ``EventSourceResponse``，心跳间隔 15 秒。
    """
    trace_id = req.trace_id or f"qa-{int(time.time() * 1000)}"
    # Java 与 AI 两侧均须放行，避免后端停用受控问答后请求仍被转发。
    managed = settings.managed_qa_configured and req.managed_approved is True
    model = managed_qa.MODEL if managed else req.model or settings.llm_model

    async def gen() -> AsyncIterator[Dict[str, str]]:
        """SSE 事件生成器：start → tool(retrieval) → delta* → end / error。"""
        yield sse_event("start", {"trace_id": trace_id, "model": model})
        if settings.sqw_public_sandbox and not managed:
            yield error_event(
                ERR_SANDBOX_RESTRICTED,
                "公开演示环境未开放模型调用，无法生成回答。请直接查看知识库，或在已配置模型的独立环境中提问。",
            )
            return
        if not managed and not llm_available(req.model, req.llm_config, req.model_configs):
            yield error_event(ERR_LLM_NOT_CONFIGURED, "未配置可用的对话模型，请联系管理员配置后重试。")
            return
        if not managed and not embedding_available(req.embedding_config):
            yield error_event(ERR_EMBEDDING_NOT_CONFIGURED, "未配置可用的向量模型，无法检索知识库。请联系管理员配置后重试。")
            return
        hits: List[Dict[str, Any]] = []
        try:
            # 推送检索开始事件，便于前端展示工具执行状态
            yield sse_event(
                "tool",
                {"name": "retrieval", "status": "running", "message": "正在检索知识库"},
            )
            if managed:
                hits = await managed_qa.retrieve(req)
            else:
                vectors = await embed_texts([req.question], embedding_config=req.embedding_config)
                hits = vector_store.search(
                    tenant_id=req.tenant_id,
                    query_embedding=vectors[0],
                    space_ids=req.space_ids,
                    top_k=req.top_k,
                    threshold=req.threshold,
                )
            # 构造引用来源列表，供前端展示与答案标注
            citations = [
                {
                    "doc_id": h["doc_id"],
                    "chunk_id": h["chunk_id"],
                    "space_id": h["space_id"],
                    "score": h["score"],
                    "snippet": h["content"][:managed_qa.MAX_TEXT] if managed else h["content"][:200],
                }
                for h in hits
            ]
            # 推送检索完成事件，携带命中数量与引用列表
            yield sse_event(
                "tool",
                {
                    "name": "retrieval",
                    "status": "completed",
                    "hits": len(hits),
                    "citations": citations,
                },
            )

            if managed:
                events = managed_qa.answer_events(req, hits)
            else:
                # 将召回片段拼接为带编号的参考资料；无命中时给出占位说明
                context_text = "\n\n".join(
                    f"[{i + 1}] {h['content']}" for i, h in enumerate(hits)
                ) or "（知识库未召回相关内容）"
                system_prompt = (
                    "你是能源运营领域的智能问答助手。请严格依据给定的知识库片段回答问题，"
                    "不确定时明确说明，并在引用处用 [1][2] 标注来源编号。回答使用简洁中文。"
                )
                messages: List[Dict[str, str]] = [{"role": "system", "content": system_prompt}]
                # 注入最近 6 条历史对话，兼顾上下文与 token 开销
                if req.history:
                    for item in req.history[-6:]:
                        messages.append({"role": item.role, "content": item.content})
                # 将知识库片段与用户问题拼接为用户消息
                user_prompt = f"知识库片段：\n{context_text}\n\n用户问题：{req.question}"
                messages.append({"role": "user", "content": user_prompt})

                events = stream_chat_events(
                    messages,
                    model=req.model,
                    model_config=req.llm_config,
                    model_configs=req.model_configs,
                )

            full: List[str] = []
            reasoning_parts: List[str] = []
            async for ev in events:
                if ev.get("type") == "reasoning":
                    # 思考过程增量：单独以 reasoning 事件推送
                    reasoning_delta = ev.get("content") or ""
                    if reasoning_delta:
                        reasoning_parts.append(reasoning_delta)
                        yield sse_event("reasoning", {"content": reasoning_delta})
                    continue
                delta = ev.get("content") or ""
                full.append(delta)
                yield sse_event("delta", {"content": delta})
            # 结束事件：返回完整回答、思考过程、引用来源与追踪信息
            yield sse_event(
                "end",
                {
                    "content": "".join(full),
                    "reasoning": "".join(reasoning_parts),
                    "citations": citations,
                    "trace_id": trace_id,
                    # 未命中时直接返回检索提示，不将其记为对话模型生成的回答。
                    "model": "" if managed and not hits else model,
                },
            )
        except AIError as exc:
            yield error_event(exc.code, exc.message)
        except Exception as exc:  # noqa: BLE001
            if managed:
                logger.warning("managed RAG failed (%s)", type(exc).__name__)
                yield error_event(ERR_MODEL_CALL_FAILED, "知识库问答失败，请稍后再试。")
                return
            logger.exception("rag ask failed")
            yield error_event(ERR_MODEL_CALL_FAILED, f"问答执行失败：{exc}")

    return EventSourceResponse(gen(), ping=15)


@router.post("/ontology/suggest")
async def ontology_suggest(req: OntologySuggestRequest):
    """本体建模建议接口：根据业务描述让 LLM 输出对象、关系与规则建议。

    流程：
    1. 校验全局 LLM 是否已配置；
    2. 拼接已有对象类型与业务描述，使用固定 JSON 结构约束的系统提示词；
    3. 以较低温度（0.2）调用非流式补全，解析 JSON 并补齐缺省字段；
    4. 返回 code=0 与模型生成的结构化建议。

    参数：
        req: 建模建议请求体。

    返回：
        成功：``{"code": 0, "objects": [...], "relations": [...], "rules": [...], "confidence": ...}``；
        失败：``{"code": 错误码, "message": 错误信息}``。
    """
    if not settings.llm_configured:
        return {
            "code": ERR_LLM_NOT_CONFIGURED,
            "message": "未配置大模型服务，无法生成建模建议",
        }
    try:
        existing = "、".join(req.existing_objects) if req.existing_objects else "无"
        # 系统提示词：约束模型输出严格的 JSON 结构（对象/属性/关系/规则/置信度）
        system_prompt = (
            "你是能源运营领域的本体建模专家。根据用户的业务描述，输出可落地的本体建模建议，"
            "严格返回 JSON，不要包含 Markdown 代码块以外的解释。JSON 结构："
            '{"objects":[{"id":"英文标识","cn":"中文名称","parent":"父类","desc":"描述",'
            '"attributes":[{"key":"属性标识","name":"中文名","type":"String/Number/Decimal/Boolean/Date/DateTime/Enum","required":true,"rule":"约束","desc":"说明"}]}],'
            '"relations":[{"id":"关系名称","subject":"起点对象","object":"终点对象","card":"1:N","desc":"说明"}],'
            '"rules":[{"id":"规则名称","type":"模型公理/数据规则","expr":"表达式","level":"error/warn","desc":"说明"}],'
            '"confidence":0.9}'
        )
        user_prompt = (
            f"已有对象类型：{existing}\n业务描述：{req.description}\n"
            "请给出 3~6 个对象类型、对象间关系与约束规则建议。"
        )
        text = await complete_chat(
            [{"role": "system", "content": system_prompt}, {"role": "user", "content": user_prompt}],
            temperature=0.2,
        )
        data = parse_json_object(text)
        # 补齐模型可能缺失的顶层字段
        data.setdefault("objects", [])
        data.setdefault("relations", [])
        data.setdefault("rules", [])
        data.setdefault("confidence", 0.85)
        return {"code": 0, **data}
    except AIError as exc:
        return {"code": exc.code, "message": exc.message}
    except Exception as exc:  # noqa: BLE001
        logger.exception("ontology suggest failed")
        return {"code": ERR_MODEL_CALL_FAILED, "message": f"AI 建模建议生成失败：{exc}"}


@router.post("/extract")
async def extract(req: ExtractRequest):
    """知识抽取接口：从文本中抽取实体与关系。

    流程：
    1. 校验 LLM 配置与待抽取文本非空；
    2. 将 schema_hint 序列化为 JSON、截断文本至 12000 字符，组装抽取提示词；
    3. 以较低温度（0.1）调用非流式补全并解析 JSON，补齐 entities/relations 字段；
    4. 返回 code=0 与抽取结果。

    参数：
        req: 知识抽取请求体。

    返回：
        成功：``{"code": 0, "entities": [...], "relations": [...]}``；
        失败：``{"code": 错误码, "message": 错误信息, "entities": [], "relations": []}``。
    """
    if not settings.llm_configured:
        return {
            "code": ERR_LLM_NOT_CONFIGURED,
            "message": "未配置大模型服务，无法执行知识抽取",
            "entities": [],
            "relations": [],
        }
    if not (req.text or "").strip():
        return {"code": ERR_EXTRACT_FAILED, "message": "待抽取文本为空", "entities": [], "relations": []}
    try:
        # schema_hint 可为任意结构，非空时序列化为 JSON 作为概念/关系配置提示
        schema_hint = json.dumps(req.schema_hint, ensure_ascii=False) if req.schema_hint else "无"
        system_prompt = (
            "你是能源运营领域的知识抽取助手。请从文本中抽取实体与关系，严格返回 JSON："
            '{"entities":[{"type":"对象类型","name":"实体名称","attributes":{"键":"值"},"confidence":0.9}],'
            '"relations":[{"subject":"主体名称","predicate":"关系名称","object":"客体名称","confidence":0.9}]}'
        )
        user_prompt = (
            f"概念/关系配置：{schema_hint}\n补充要求：{req.instruction or '无'}\n"
            f"待抽取文本：\n{req.text[:12000]}"
        )
        text = await complete_chat(
            [{"role": "system", "content": system_prompt}, {"role": "user", "content": user_prompt}],
            temperature=0.1,
        )
        data = parse_json_object(text)
        data.setdefault("entities", [])
        data.setdefault("relations", [])
        return {"code": 0, **data}
    except AIError as exc:
        return {
            "code": exc.code,
            "message": exc.message,
            "entities": [],
            "relations": [],
        }
    except Exception as exc:  # noqa: BLE001
        logger.exception("extract failed")
        return {
            "code": ERR_EXTRACT_FAILED,
            "message": f"知识抽取失败：{exc}",
            "entities": [],
            "relations": [],
        }


@router.post("/agent/chat")
async def agent_chat(req: AgentChatRequest):
    """业务智能体对话接口（SSE）。

    将请求体转换为字典后直接交给 ``agent_runtime.run_agent_stream``，
    由其完成 Skills 匹配、内置工具与 MCP 工具接入、Function Calling 工具循环，
    并以 SSE 推送 start / skill / delta / tool / end / error 事件。

    参数：
        req: 智能体对话请求体。

    返回：
        ``EventSourceResponse``，心跳间隔 15 秒。
    """
    payload = req.model_dump(by_alias=True)
    return EventSourceResponse(run_agent_stream(payload), ping=15)


@router.post("/skills/test-match")
async def skills_test_match(req: SkillTestRequest):
    """Skill 触发匹配测试接口（不调用大模型，仅执行规则匹配与打分）。

    用于「AI 工作台」的 Skill 测试面板：输入问题与候选 Skill 列表，
    返回最终命中的 Skill（含分数、排名、命中证据）以及每个 Skill 的诊断明细
    （未命中原因：disabled / none / all / no_evidence / threshold / topk）。

    参数：
        req: 测试请求体（question、skills、可选 max_hits / min_score / trace_id）。

    返回：
        包含 code=0、question、matched、details、trace_id 的结果字典；
        matched / details 中不返回完整 prompt 正文，仅返回 promptPreview。
    """
    result = evaluate_skills(
        req.question,
        req.skills,
        max_hits=req.max_hits,
        min_score=req.min_score,
    )

    def _public(skill: Dict[str, Any]) -> Dict[str, Any]:
        """提取 Skill 的公开摘要字段，避免把完整 prompt 返回给前端。"""
        trigger = str(skill.get("trigger") or skill.get("triggerCond") or skill.get("trigger_cond") or "")
        prompt = str(skill.get("prompt") or "")
        return {
            "id": skill.get("id") or 0,
            "name": str(skill.get("name") or "未命名 Skill"),
            "trigger": trigger,
            "promptPreview": prompt[:120],
        }

    matched = []
    for item in result["matched"]:
        entry = _public(item["skill"])
        entry.update(
            {
                "score": item["score"],
                "rank": item["rank"],
                "priority": item.get("priority", 0),
                "matchedBy": item["matchedBy"],
            }
        )
        matched.append(entry)

    details = []
    for item in result["details"]:
        entry = _public(item["skill"])
        entry.update(
            {
                "score": item["score"],
                "threshold": item["threshold"],
                "matched": item["matched"],
                "reason": item["reason"],
                "priority": item.get("priority", 0),
                "matchedBy": item["matchedBy"],
            }
        )
        if item.get("rank") is not None:
            entry["rank"] = item["rank"]
        details.append(entry)

    return {
        "code": 0,
        "question": req.question,
        "matched": matched,
        "details": details,
        "trace_id": req.trace_id or "",
    }


@router.post("/mcp/test")
async def mcp_test(req: McpTestRequest):
    """真实连接 MCP 服务，完成 initialize 握手并拉取 tools/list。

    参数：
        req: MCP 测试请求体（transport、endpoint、auth_type、secret、name）。

    返回：
        test_mcp_server 返回的连接结果字典（含 ok、status、tools、protocol、elapsedMs 等）。
    """
    result = await test_mcp_server(
        transport=req.transport,
        endpoint=req.endpoint,
        auth_type=req.auth_type,
        secret=req.secret,
        name=req.name or "",
    )
    return result


@router.post("/mcp/tools")
async def mcp_tools(req: McpTestRequest):
    """MCP 工具发现接口：与 /mcp/test 行为一致，返回握手结果与 tools/list 工具清单。

    参数：
        req: MCP 请求体。

    返回：
        同 mcp_test 的连接结果字典。
    """
    return await mcp_test(req)


@router.post("/models/test")
async def model_test(req: ModelTestRequest):
    """使用模型市场配置真实发起一次最小模型调用，验证连通性与密钥。

    判定逻辑：
    - 若角色/名称含“检索”“Embedding”或模型名含 embedding/bge/向量，则按向量模型处理：
      调用 ``embed_texts(["ping"])`` 并返回向量维度；
    - 否则按对话模型处理：以 ``temperature=0, max_tokens=8`` 请求模型回复 OK，
      返回耗时与截断后的回复内容。

    参数：
        req: 模型测试请求体（endpoint、apiKey、model、role、name 等）。

    返回：
        包含 code、ok、latencyMs、message、model 的结果字典；
        未配置 endpoint 或 apiKey 时 ok=False；异常时返回错误码与耗时。
    """
    if not req.endpoint or not (req.apiKey or "").strip():
        return {"code": 0, "ok": False, "message": "请先配置模型 Endpoint 与 API Key"}
    started = time.perf_counter()
    # 构造模型配置字典，供 llm 模块解析 endpoint / apiKey / model
    cfg = {
        "name": req.model or req.name or "",
        "endpoint": req.endpoint,
        "apiKey": req.apiKey,
    }
    try:
        model_label = (req.model or req.name or "").lower()
        # 综合 role、模型名与名称判断是否为向量模型
        is_embedding = (
            str(req.role or "") in ("检索", "Embedding", "embedding")
            or "embedding" in model_label
            or "bge" in model_label
            or "向量" in str(req.role or "")
            or "向量" in str(req.name or "")
        )
        if is_embedding:
            vectors = await embed_texts(["ping"], embedding_config=cfg)
            elapsed = int((time.perf_counter() - started) * 1000)
            dim = len(vectors[0]) if vectors else 0
            return {
                "code": 0,
                "ok": True,
                "latencyMs": elapsed,
                "message": f"向量模型连通性测试通过（维度 {dim}）",
                "model": req.model or req.name,
            }
        text = await complete_chat(
            [{"role": "user", "content": "请回复 OK"}],
            temperature=0.0,
            max_tokens=8,
            model=req.model or req.name or None,
            model_config=cfg,
        )
        elapsed = int((time.perf_counter() - started) * 1000)
        return {
            "code": 0,
            "ok": True,
            "latencyMs": elapsed,
            "message": f"模型连通性测试通过：{(text or 'OK')[:60]}",
            "model": req.model or req.name,
        }
    except AIError as exc:
        return {
            "code": exc.code,
            "ok": False,
            "latencyMs": int((time.perf_counter() - started) * 1000),
            "message": exc.message,
        }
    except Exception as exc:  # noqa: BLE001
        logger.exception("model connectivity test failed")
        return {
            "code": ERR_MODEL_CALL_FAILED,
            "ok": False,
            "latencyMs": int((time.perf_counter() - started) * 1000),
            "message": f"模型连通性测试失败：{exc}",
        }


@router.post("/alarm/judge")
async def alarm_judge(req: AlarmJudgeRequest):
    """LLM + 本体/规则证据链动态生成设备告警六步研判。

    流程：
    1. 校验 LLM 可用性；
    2. 将证据上下文 JSON 截断至 12000 字符，配合约束六步证据链的固定 JSON 结构系统提示词；
    3. 调用非流式补全并解析 JSON；若 steps 非有效列表则返回 60003；
    4. 对每个 step 规范化补齐 key/title/subtitle/status/summary/kv/metrics 字段，
       对顶层补齐 matched/device/notice/verdict/summary/actions/info 字段；
    5. 附加 code=0 与 source="llm+ontology+rules" 返回。

    参数：
        req: 告警研判请求体（device、evidence、模型配置）。

    返回：
        规范化后的六步研判结果字典；失败时返回 ``{"code": 错误码, "message": 错误信息}``。
    """
    managed = settings.managed_qa_configured and req.managed_approved
    if settings.sqw_public_sandbox and not managed:
        return {"code": ERR_SANDBOX_RESTRICTED, "message": "当前环境未启用受控研判。"}
    if not managed and not llm_available(None, req.llm_config, req.model_configs):
        return {
            "code": ERR_LLM_NOT_CONFIGURED,
            "message": "未配置大模型服务，无法执行智能研判",
        }
    evidence = req.evidence or {}
    # 系统提示词：规定六步证据链（signal/performance/topology/rules/cause/action）与 JSON 字段
    system_prompt = (
        "你是能源设备告警研判专家。请严格依据给定的本体对象、属性、关系、规则、知识库片段与设备输入，"
        "按「告警信号识别 → 设备性能分析 → 拓扑关联分析 → 标准规则匹配 → 根因推理 → 处置建议」六步输出证据链。"
        "严格返回 JSON（不要 Markdown 代码块以外解释），结构如下："
        '{"matched":true,"device":"设备","notice":"研判说明","verdict":"一句话结论",'
        '"summary":"总体研判摘要","actions":["处置建议1","处置建议2"],'
        '"info":[{"label":"设备名称","value":"..."},{"label":"设备类型","value":"..."}],'
        '"steps":[{"key":"signal","title":"告警信号识别","subtitle":"Alarm · 本体对象匹配",'
        '"summary":"该步骤分析","kv":[{"label":"告警类型","value":"..."}],'
        '"metrics":[{"label":"指标名","value":"数值","unit":"单位"}]}]}'
        "。steps 必须包含 signal/performance/topology/rules/cause/action 六步，kv 与 metrics 可为空数组；"
        "所有数值与事实必须来自输入证据或明确标注为「待接入/待确认」，不要编造不存在的监测数据。"
    )
    user_prompt = (
        f"待研判设备：{req.device}\n"
        f"证据上下文（JSON）：{json.dumps(evidence, ensure_ascii=False, default=str)[:12000]}\n"
        "请输出六步证据链与可执行处置建议。"
    )
    try:
        messages = [{"role": "system", "content": system_prompt}, {"role": "user", "content": user_prompt}]
        if managed:
            text = "".join([ev["content"] async for ev in managed_qa.chat_events(messages, purpose="alarm")])
        else:
            text = await complete_chat(
                messages, temperature=0.2, model_config=req.llm_config, model_configs=req.model_configs,
            )
        data = parse_json_object(text)
        steps = data.get("steps")
        if not isinstance(steps, list) or not steps:
            return {"code": ERR_MODEL_CALL_FAILED, "message": "模型未返回有效的六步证据链"}
        if managed:
            if [s.get("key") for s in steps if isinstance(s, dict)] != [
                "signal", "performance", "topology", "rules", "cause", "action"
            ] or len(steps) != 6:
                return {"code": ERR_MODEL_CALL_FAILED, "message": "研判步骤不完整。"}
            data["model"] = managed_qa.MODEL
        # 规范化字段，兼容模型可能省略的字段
        for idx, step in enumerate(steps):
            if not isinstance(step, dict):
                # 非字典步骤包装为默认步骤结构
                steps[idx] = {"key": f"step{idx}", "title": f"步骤 {idx + 1}", "subtitle": "", "summary": str(step)}
                continue
            step.setdefault("key", f"step{idx}")
            step.setdefault("title", f"步骤 {idx + 1}")
            step.setdefault("subtitle", "")
            step.setdefault("status", "done")
            step.setdefault("summary", "")
            # kv 与 metrics 必须是列表，否则置为空列表
            if not isinstance(step.get("kv"), list):
                step["kv"] = []
            if not isinstance(step.get("metrics"), list):
                step["metrics"] = []
        data["steps"] = steps
        data.setdefault("matched", True)
        data.setdefault("device", req.device)
        data.setdefault("notice", "")
        data.setdefault("verdict", "已完成智能研判")
        data.setdefault("summary", "")
        if not isinstance(data.get("actions"), list):
            data["actions"] = []
        if not isinstance(data.get("info"), list):
            data["info"] = []
        data["code"] = 0
        data["source"] = "llm+ontology+rules"
        return data
    except AIError as exc:
        return {"code": exc.code, "message": exc.message}
    except Exception as exc:  # noqa: BLE001
        if managed:
            logger.warning("managed alarm analysis failed (%s)", type(exc).__name__)
            return {"code": ERR_MODEL_CALL_FAILED, "message": "研判结果无法解析。"}
        logger.exception("alarm judge failed")
        return {"code": ERR_MODEL_CALL_FAILED, "message": f"告警研判生成失败：{exc}"}
