"""公开沙箱内仅经受控中继执行知识问答、智能体及工作流对话。"""

import json
import math
import re
from typing import AsyncIterator

import httpx

from . import vector_store
from .config import settings
from .errors import AIError, ERR_MODEL_CALL_FAILED, ERR_SANDBOX_RESTRICTED
from .schemas import RagAskRequest, RecallRequest

MODEL = "DeepSeek-Flash"
MAX_TEXT = 1000
MAX_HITS = 10
MIN_SCORE = 0.35
MAX_SCORE_GAP = 0.12

# 只允许传入业务文本，拒绝提示词或工作流变量中明显的凭据。
_CREDENTIAL = re.compile(
    r"(?i)\bsk-[a-z0-9_-]{16,}|\bbearer\s+[a-z0-9._-]{12,}|"
    r"""(?:api[_-]?key|access[_-]?token|password|client[_-]?secret|authorization)["']?\s*[:=]\s*["']?[^\s"',}]{4,}"""
)


def check_public_text(text: str) -> None:
    if _CREDENTIAL.search(text):
        raise AIError(ERR_SANDBOX_RESTRICTED, "输入包含疑似凭据，请移除敏感信息后重试。")


def _client() -> httpx.AsyncClient:
    if not settings.managed_qa_configured:
        raise AIError(ERR_SANDBOX_RESTRICTED, "当前环境未开通受控知识问答。")
    return httpx.AsyncClient(
        base_url="http://qa-relay:8011",
        headers={"X-QA-Token": settings.sqw_qa_token},
        timeout=httpx.Timeout(90, connect=3),
        trust_env=False,
        follow_redirects=False,
    )


def _check(response: httpx.Response) -> None:
    if response.status_code == 429:
        raise AIError(ERR_MODEL_CALL_FAILED, "知识问答已达调用限额，请稍后再试。", http_status=429)
    if response.status_code != 200:
        raise AIError(ERR_MODEL_CALL_FAILED, "知识问答服务暂不可用，请稍后再试。", http_status=502)


def _padded(vector: list) -> list[float]:
    # BGE-M3 原生 1024 维，入库、查询均补零以匹配现有 vector(1536)，余弦相似度不变。
    if (not isinstance(vector, list) or len(vector) != 1024
            or not all(type(x) in (int, float) and math.isfinite(x) for x in vector)
            or not any(vector)):
        raise ValueError("invalid embedding")
    return vector + [0.0] * 512


async def embed(texts: list[str]) -> list[list[float]]:
    if not 1 <= len(texts) <= 20 or any(not t.strip() or len(t) > MAX_TEXT for t in texts):
        raise AIError(ERR_MODEL_CALL_FAILED, "每次最多向量化 20 段文本，每段须为 1 至 1000 字。")
    for text in texts:
        check_public_text(text)
    vectors = []
    try:
        async with _client() as client:
            for start in range(0, len(texts), 10):
                batch = texts[start:start + 10]
                response = await client.post("/embed", json={"texts": batch})
                _check(response)
                rows = response.json()["vectors"]
                if not isinstance(rows, list) or len(rows) != len(batch):
                    raise ValueError("unexpected number of embeddings")
                vectors.extend(_padded(row) for row in rows)
    except (httpx.HTTPError, ValueError, TypeError, KeyError, OverflowError):
        raise AIError(ERR_MODEL_CALL_FAILED, "向量服务未返回有效结果，请稍后再试。", http_status=502) from None
    return vectors


def search_options(req: RagAskRequest | RecallRequest) -> dict:
    return {
        "top_k": max(1, min(req.top_k, MAX_HITS)),
        "threshold": max(MIN_SCORE, min(req.threshold, 1.0)),
    }


async def retrieve(req: RagAskRequest | RecallRequest) -> list[dict]:
    query = req.question if isinstance(req, RagAskRequest) else req.query
    if not query.strip() or len(query) > MAX_TEXT:
        raise AIError(ERR_MODEL_CALL_FAILED, "请输入 1 至 1000 字的问题。")
    vector, = await embed([query])
    options = search_options(req)
    hits = vector_store.search(
        tenant_id=req.tenant_id, query_embedding=vector, space_ids=req.space_ids,
        exact=True, managed_qa=True, **options,
    )
    # TopK 是上限。与最相关结果差距过大的片段不作为引用，也不发给模型。
    if not hits:
        return []
    floor = max(options["threshold"], hits[0]["score"] - MAX_SCORE_GAP)
    return [h for h in hits if h["score"] >= floor and h["content"][:MAX_TEXT].strip()]


async def answer_events(req: RagAskRequest, hits: list[dict]) -> AsyncIterator[dict]:
    if not hits:
        yield {"type": "delta", "content": "所选知识库中未找到相关资料，无法据此回答。请调整检索范围或补充资料。"}
        return
    # 按白名单重新构造请求，不透传客户端指定的模型、连接、工具或系统提示。
    payload = {
        "question": req.question,
        "snippets": [h["content"][:MAX_TEXT] for h in hits[:MAX_HITS]],
        "history": [
            {"role": item.role, "content": item.content[:800]}
            for item in (req.history or [])[-6:]
            if item.role in ("user", "assistant") and item.content[:800].strip()
        ],
    }
    async for event in _stream("/answer", payload):
        yield event


async def chat_events(messages: list[dict], *, purpose: str) -> AsyncIterator[dict]:
    """只抽取文本对话，角色提示作为业务要求传入，外部模型配置和工具均不透传。"""
    if not messages or messages[-1].get("role") != "user":
        raise AIError(ERR_MODEL_CALL_FAILED, "请输入对话内容。")
    question = messages[-1].get("content")
    if not isinstance(question, str) or not question.strip() or len(question) > 14000:
        raise AIError(ERR_MODEL_CALL_FAILED, "对话输入为空或上下文过长，请精简后重试。")
    instruction = messages[0].get("content") if messages[0].get("role") == "system" else ""
    if not isinstance(instruction, str) or len(instruction) > 4000:
        raise AIError(ERR_MODEL_CALL_FAILED, "业务提示词过长，请精简到 4000 字以内。")
    history = [
        {"role": turn["role"], "content": turn["content"][:800]}
        for turn in messages[:-1]
        if turn.get("role") in ("assistant", "user") and isinstance(turn.get("content"), str)
        and turn["content"][:800].strip()
    ][-6:]
    payload = {"purpose": purpose, "instruction": instruction, "history": history, "question": question}
    async for event in _stream("/chat", payload):
        yield event


async def _stream(path: str, payload: dict) -> AsyncIterator[dict]:
    for field in ("instruction", "question"):
        check_public_text(payload.get(field, ""))
    for turn in payload["history"]:
        check_public_text(turn["content"])
    has_text = False
    try:
        async with _client() as client:
            async with client.stream("POST", path, json=payload) as response:
                _check(response)
                if response.headers.get("content-type", "").split(";")[0].strip().lower() != "application/x-ndjson":
                    raise ValueError("unexpected content type")
                async for line in response.aiter_lines():
                    if not line.strip():
                        continue
                    event = json.loads(line)
                    if not isinstance(event, dict):
                        break
                    if set(event) == {"done"} and event["done"] is True and has_text:
                        return
                    content = event.get("content")
                    if set(event) != {"content"} or not isinstance(content, str):
                        break
                    if content:
                        has_text |= bool(content.strip())
                        yield {"type": "delta", "content": content}
    except (httpx.HTTPError, ValueError):
        pass
    # 缺少 done 或仅返回空白不能让 Java 把中断的回答保存成成功记录。
    raise AIError(ERR_MODEL_CALL_FAILED, "问答服务未返回完整回答，请稍后再试。", http_status=502)
