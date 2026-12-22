"""大模型与 Embedding 调用封装模块。

职责：
- 基于 litellm 统一封装 OpenAI 兼容协议的 Chat Completions 与 Embeddings 调用；
- 支持从环境变量或“模型市场”传入的模型配置（model_config / model_configs）解析模型参数；
- 提供流式对话、流式 Function/Tool Calling、非流式补全、文本向量化与 JSON 稳健解析能力。

主要流程：
1. 解析模型参数（``_resolve_llm`` / ``_resolve_embedding``）：优先使用请求携带的模型配置，
   其次回退到环境变量配置；未配置时抛出带错误码的 ``AIError``；
2. 模型名若无 ``/`` 前缀，自动补 ``openai/`` 前缀以走 litellm 的 OpenAI 兼容适配器；
3. 通过 ``litellm.acompletion`` / ``litellm.aembedding`` 发起异步调用，统一将底层异常
   包装为 ``AIError(ERR_MODEL_CALL_FAILED, ..., http_status=502)``。

与其他模块/后端/数据库的关系：
- 供 ``routers/chat.py``、``agent_runtime.py``、``workflow.py`` 调用；
- 不直接访问数据库或后端 HTTP 接口，仅与外部模型服务通信。
"""

import json
import logging
import re
import time
from typing import Any, AsyncIterator, Dict, List, Optional

import litellm

from .config import settings
from .errors import (
    AIError,
    ERR_EMBEDDING_NOT_CONFIGURED,
    ERR_LLM_NOT_CONFIGURED,
    ERR_MODEL_CALL_FAILED,
    ERR_SANDBOX_RESTRICTED,
)

logger = logging.getLogger("ai-service.llm")


def _ensure_llm() -> None:
    """校验 LLM 是否已配置，未配置时抛出 60001 错误。

    异常：
        AIError: 错误码 ERR_LLM_NOT_CONFIGURED，HTTP 状态码 400。
    """
    if not settings.llm_configured:
        raise AIError(
            ERR_LLM_NOT_CONFIGURED,
            "未配置大模型服务，请设置 LLM_BASE_URL、LLM_API_KEY 与 LLM_MODEL 后重启 ai-service",
            http_status=400,
        )


def _resolve_llm(
    model: Optional[str] = None,
    model_config: Optional[Dict[str, Any]] = None,
    model_configs: Optional[Dict[str, Any]] = None,
) -> tuple:
    """解析模型调用参数：优先使用模型市场传入的配置，其次环境变量。

    参数：
        model: 请求指定的模型名（可为空）。
        model_config: 直接传入的单个模型配置字典，支持键：
            endpoint / baseUrl / base_url（服务地址），
            apiKey / api_key / key（密钥），
            model / name（模型名）。
        model_configs: 模型市场配置映射（模型名 → 配置字典），当未直接提供 model_config 时
            会按 ``model`` 名在其中查找。

    返回：
        ``(model_name, base_url, api_key)`` 三元组；其中 model_name 已补齐 ``openai/`` 前缀。

    异常：
        AIError: 解析后仍缺少 base_url、api_key 或模型名时抛出 ERR_LLM_NOT_CONFIGURED（HTTP 400）。
    """
    # 模型市场可覆盖 endpoint、密钥和提供商，公开环境在解析任何配置前拒绝调用。
    if settings.sqw_public_sandbox:
        raise AIError(ERR_SANDBOX_RESTRICTED, "公开演示环境未开放外部模型调用", http_status=403)
    # 先以环境变量配置作为兜底
    base_url = settings.llm_base_url
    api_key = settings.llm_api_key
    model_name = model or settings.llm_model
    cfg: Optional[Dict[str, Any]] = None
    # 优先采用直接传入的单模型配置
    if isinstance(model_config, dict) and model_config:
        cfg = model_config
    # 否则按模型名从模型市场配置映射中查找
    elif isinstance(model_configs, dict) and model:
        candidate = model_configs.get(model)
        if isinstance(candidate, dict):
            cfg = candidate
    if cfg:
        # 兼容多种字段命名风格（驼峰/下划线/简写）
        endpoint = str(cfg.get("endpoint") or cfg.get("baseUrl") or cfg.get("base_url") or "").strip()
        key = str(cfg.get("apiKey") or cfg.get("api_key") or cfg.get("key") or "").strip()
        name = str(cfg.get("model") or cfg.get("name") or model_name or "").strip()
        # 仅当配置项非空时才覆盖默认值
        if endpoint:
            base_url = endpoint
        if key:
            api_key = key
        if name:
            model_name = name
    if not (base_url and api_key and model_name):
        raise AIError(
            ERR_LLM_NOT_CONFIGURED,
            "未配置大模型服务，请设置 LLM_BASE_URL、LLM_API_KEY 与 LLM_MODEL，或在模型市场配置真实密钥",
            http_status=400,
        )
    # litellm 通过 provider 前缀选择适配器，未指定时统一走 OpenAI 兼容接口
    if "/" not in model_name:
        model_name = f"openai/{model_name}"
    return model_name, base_url, api_key


def llm_available(
    model: Optional[str] = None,
    model_config: Optional[Dict[str, Any]] = None,
    model_configs: Optional[Dict[str, Any]] = None,
) -> bool:
    """判断在当前请求参数下 LLM 是否可用。

    通过尝试解析模型参数来判定，不实际发起网络调用。

    参数：
        model: 请求指定的模型名。
        model_config: 单模型配置。
        model_configs: 模型市场配置映射。

    返回：
        True 表示可解析出完整的模型参数；False 表示会抛出未配置错误。
    """
    try:
        _resolve_llm(model, model_config, model_configs)
        return True
    except AIError:
        return False


def _ensure_embedding() -> None:
    """校验 Embedding 是否已配置，未配置时抛出 60002 错误。

    异常：
        AIError: 错误码 ERR_EMBEDDING_NOT_CONFIGURED，HTTP 状态码 400。
    """
    if not settings.embedding_configured:
        raise AIError(
            ERR_EMBEDDING_NOT_CONFIGURED,
            "未配置 Embedding 服务，请设置 EMBEDDING_API_KEY（或 LLM_API_KEY）后重启 ai-service",
            http_status=400,
        )


def _llm_model_name() -> str:
    """返回环境变量配置的 LLM 模型名，缺少 provider 前缀时补 ``openai/``。"""
    model = settings.llm_model
    if "/" in model:
        return model
    return f"openai/{model}"


def _embedding_model_name() -> str:
    """返回环境变量配置的 Embedding 模型名，缺少 provider 前缀时补 ``openai/``。"""
    model = settings.embedding_model
    if "/" in model:
        return model
    return f"openai/{model}"


def _extract_reasoning(delta: Any) -> str:
    """从流式 delta 中提取模型思考过程（reasoning）增量文本。

    兼容多种 OpenAI 兼容服务商的字段命名：
    - ``reasoning_content``（DeepSeek-R1 等）
    - ``reasoning``（OpenRouter / 部分中转）
    - ``thinking``（部分国产模型）

    参数：
        delta: litellm 流式分片的 delta 对象或字典。

    返回：
        思考过程增量文本；不存在时返回空字符串。
    """
    if delta is None:
        return ""
    for key in ("reasoning_content", "reasoning", "thinking"):
        value: Any = None
        if isinstance(delta, dict):
            value = delta.get(key)
        else:
            value = getattr(delta, key, None)
            # litellm 对非标准字段可能放入 model_extra
            if not value:
                extra = getattr(delta, "model_extra", None)
                if isinstance(extra, dict):
                    value = extra.get(key)
        if value:
            return str(value)
    return ""


async def stream_chat_events(
    messages: List[Dict[str, str]],
    temperature: Optional[float] = None,
    max_tokens: Optional[int] = None,
    model: Optional[str] = None,
    model_config: Optional[Dict[str, Any]] = None,
    model_configs: Optional[Dict[str, Any]] = None,
) -> AsyncIterator[Dict[str, str]]:
    """流式调用 OpenAI 兼容 Chat Completions，同时产出正文与思考过程事件。

    参数：
        messages: OpenAI 风格消息列表（role/content）。
        temperature: 采样温度；为空时使用全局默认值 settings.llm_temperature。
        max_tokens: 最大输出 token；为空时使用全局默认值 settings.llm_max_tokens。
        model: 模型名（可选）。
        model_config / model_configs: 模型市场配置（可选）。

    产出：
        - ``{"type": "reasoning", "content": "..."}``：模型思考过程增量（部分模型支持）；
        - ``{"type": "delta", "content": "..."}``：模型正文增量。

    异常：
        AIError: 模型未配置（60001）或调用失败（60003，HTTP 502）。
    """
    # 解析最终使用的模型名、接口地址与密钥
    model_name, api_base, api_key = _resolve_llm(model, model_config, model_configs)
    try:
        # 以流式方式发起 Chat Completions 请求
        response = await litellm.acompletion(
            model=model_name,
            api_base=api_base,
            api_key=api_key,
            messages=messages,
            temperature=settings.llm_temperature if temperature is None else temperature,
            max_tokens=settings.llm_max_tokens if max_tokens is None else max_tokens,
            stream=True,
        )
        # 逐个消费流式分片，分别提取思考过程与正文
        async for chunk in response:
            choices = getattr(chunk, "choices", None)
            if not choices:
                continue
            delta = getattr(choices[0], "delta", None)
            if delta is None:
                continue
            reasoning = _extract_reasoning(delta)
            if reasoning:
                yield {"type": "reasoning", "content": reasoning}
            content = getattr(delta, "content", None) if not isinstance(delta, dict) else delta.get("content")
            if content:
                yield {"type": "delta", "content": str(content)}
    except AIError:
        raise
    except Exception as exc:  # noqa: BLE001
        # 记录完整堆栈并统一包装为模型调用失败错误
        logger.exception("LLM streaming call failed")
        raise AIError(ERR_MODEL_CALL_FAILED, f"大模型调用失败：{exc}", http_status=502) from exc


async def stream_chat(
    messages: List[Dict[str, str]],
    temperature: Optional[float] = None,
    max_tokens: Optional[int] = None,
    model: Optional[str] = None,
    model_config: Optional[Dict[str, Any]] = None,
    model_configs: Optional[Dict[str, Any]] = None,
) -> AsyncIterator[str]:
    """流式调用 OpenAI 兼容 Chat Completions，仅逐段产出正文文本。

    说明：保留该函数兼容既有调用方；需要同时获取思考过程时使用 ``stream_chat_events``。

    产出：
        模型返回的增量文本片段（delta content）。

    异常：
        AIError: 模型未配置（60001）或调用失败（60003，HTTP 502）。
    """
    async for ev in stream_chat_events(
        messages,
        temperature=temperature,
        max_tokens=max_tokens,
        model=model,
        model_config=model_config,
        model_configs=model_configs,
    ):
        if ev.get("type") == "delta":
            yield ev.get("content") or ""


async def stream_chat_step(
    messages: List[Dict[str, Any]],
    tools: Optional[List[Dict[str, Any]]] = None,
    tool_choice: Optional[str] = None,
    temperature: Optional[float] = None,
    max_tokens: Optional[int] = None,
    model: Optional[str] = None,
    model_config: Optional[Dict[str, Any]] = None,
    model_configs: Optional[Dict[str, Any]] = None,
) -> AsyncIterator[Dict[str, Any]]:
    """流式调用支持 Function/Tool Calling 的 Chat Completions。

    逐段产出 {"type": "delta", "content": ...}；若模型返回工具调用，
    在流结束后产出 {"type": "tool_calls", "tool_calls": [...]}。

    参数：
        messages: 消息列表，可包含 assistant 的 tool_calls 与 role=tool 的工具结果消息。
        tools: OpenAI 风格的函数工具 schema 列表；为空则不启用工具调用。
        tool_choice: 工具选择策略；默认 ``auto``。
        temperature / max_tokens: 生成参数，为空时使用全局默认值。
        model / model_config / model_configs: 模型及配置。

    产出：
        - 文本增量事件 ``{"type": "delta", "content": ...}``；
        - 流结束后如存在工具调用，产出 ``{"type": "tool_calls", "tool_calls": [...]}``，
          其中工具调用已按 index 聚合，缺失的 id 会自动生成，空参数补为 ``"{}"``。

    异常：
        AIError: 模型未配置（60001）或调用失败（60003，HTTP 502）。
    """
    model_name, api_base, api_key = _resolve_llm(model, model_config, model_configs)
    kwargs: Dict[str, Any] = {
        "model": model_name,
        "api_base": api_base,
        "api_key": api_key,
        "messages": messages,
        "temperature": settings.llm_temperature if temperature is None else temperature,
        "max_tokens": settings.llm_max_tokens if max_tokens is None else max_tokens,
        "stream": True,
    }
    # 仅在提供了工具 schema 时才传递 tools 与 tool_choice 参数
    if tools:
        kwargs["tools"] = tools
        kwargs["tool_choice"] = tool_choice or "auto"
    # 工具调用在流式响应中按 index 分片到达，需要按索引累加 id、函数名与参数字符串
    tool_acc: Dict[int, Dict[str, Any]] = {}
    try:
        response = await litellm.acompletion(**kwargs)
        async for chunk in response:
            choices = getattr(chunk, "choices", None)
            if not choices:
                continue
            delta = getattr(choices[0], "delta", None)
            if delta is None:
                continue
            # 思考过程增量（部分模型支持，如 DeepSeek-R1 的 reasoning_content）
            reasoning = _extract_reasoning(delta)
            if reasoning:
                yield {"type": "reasoning", "content": reasoning}
            # 文本增量直接透传
            content = getattr(delta, "content", None)
            if content:
                yield {"type": "delta", "content": content}
            # 处理工具调用分片
            tool_calls = getattr(delta, "tool_calls", None) or []
            for tc in tool_calls:
                idx = getattr(tc, "index", None)
                if idx is None:
                    # 无 index 时按当前已收集的工具数量顺延编号
                    idx = len(tool_acc)
                item = tool_acc.setdefault(
                    int(idx),
                    {"id": "", "type": "function", "function": {"name": "", "arguments": ""}},
                )
                tc_id = getattr(tc, "id", None)
                if tc_id:
                    item["id"] = str(tc_id)
                fn = getattr(tc, "function", None)
                if fn is not None:
                    # 函数名可能分片到达，逐段拼接
                    name = getattr(fn, "name", None)
                    if name:
                        if not item["function"]["name"]:
                            item["function"]["name"] = str(name)
                        else:
                            item["function"]["name"] += str(name)
                    # 参数 JSON 字符串同样分片到达，逐段拼接
                    args = getattr(fn, "arguments", None)
                    if args:
                        item["function"]["arguments"] += str(args)
        # 流结束后统一整理工具调用列表并按索引排序输出
        if tool_acc:
            calls = [tool_acc[k] for k in sorted(tool_acc.keys())]
            for call in calls:
                # 补齐缺失的调用 ID 与空参数，保证后续可回填到 messages
                if not call.get("id"):
                    call["id"] = f"call_{int(time.time() * 1000)}_{len(calls)}"
                if not call["function"].get("arguments"):
                    call["function"]["arguments"] = "{}"
            yield {"type": "tool_calls", "tool_calls": calls}
    except AIError:
        raise
    except Exception as exc:  # noqa: BLE001
        logger.exception("LLM streaming tool call failed")
        raise AIError(ERR_MODEL_CALL_FAILED, f"大模型调用失败：{exc}", http_status=502) from exc


async def complete_chat(
    messages: List[Dict[str, str]],
    temperature: Optional[float] = None,
    max_tokens: Optional[int] = None,
    model: Optional[str] = None,
    model_config: Optional[Dict[str, Any]] = None,
    model_configs: Optional[Dict[str, Any]] = None,
) -> str:
    """非流式调用 Chat Completions，返回完整回复文本。

    用于 JSON 结构化输出类场景（本体建模建议、知识抽取、告警研判、模型连通性测试）。

    参数：
        messages: 消息列表。
        temperature / max_tokens: 生成参数，为空时使用全局默认值。
        model / model_config / model_configs: 模型及配置。

    返回：
        模型回复的完整文本内容（可能为空字符串）。

    异常：
        AIError: 模型未配置（60001）或调用失败（60003，HTTP 502）。
    """
    model_name, api_base, api_key = _resolve_llm(model, model_config, model_configs)
    try:
        # 非流式请求，一次性返回完整响应
        response = await litellm.acompletion(
            model=model_name,
            api_base=api_base,
            api_key=api_key,
            messages=messages,
            temperature=settings.llm_temperature if temperature is None else temperature,
            max_tokens=settings.llm_max_tokens if max_tokens is None else max_tokens,
            stream=False,
        )
        return response.choices[0].message.content or ""
    except AIError:
        raise
    except Exception as exc:  # noqa: BLE001
        logger.exception("LLM completion failed")
        raise AIError(ERR_MODEL_CALL_FAILED, f"大模型调用失败：{exc}", http_status=502) from exc


def _resolve_embedding(embedding_config: Optional[Dict[str, Any]] = None) -> tuple:
    """解析 Embedding 调用参数：优先使用传入配置，其次环境变量（含复用 LLM 配置）。

    参数：
        embedding_config: 可选的向量模型配置字典，支持键：
            endpoint / baseUrl（服务地址），
            apiKey / api_key / key（密钥），
            model / name（模型名）。

    返回：
        ``(model_name, base_url, api_key)`` 三元组；model_name 已补齐 ``openai/`` 前缀。

    异常：
        AIError: 缺少必要参数时抛出 ERR_EMBEDDING_NOT_CONFIGURED（HTTP 400）。
    """
    if settings.sqw_public_sandbox:
        raise AIError(ERR_SANDBOX_RESTRICTED, "公开演示环境未开放外部向量模型调用", http_status=403)
    # 环境变量兜底：Base URL 与 API Key 均支持从 LLM 配置回退
    base_url = settings.effective_embedding_base_url
    api_key = settings.effective_embedding_api_key
    model_name = _embedding_model_name()
    if isinstance(embedding_config, dict) and embedding_config:
        endpoint = str(embedding_config.get("endpoint") or embedding_config.get("baseUrl") or "").strip()
        key = str(embedding_config.get("apiKey") or embedding_config.get("api_key") or embedding_config.get("key") or "").strip()
        name = str(embedding_config.get("model") or embedding_config.get("name") or "").strip()
        if endpoint:
            base_url = endpoint
        if key:
            api_key = key
        if name:
            # 传入模型名缺少 provider 前缀时补齐 openai/
            model_name = f"openai/{name}" if "/" not in name else name
    if not (base_url and api_key and model_name):
        raise AIError(
            ERR_EMBEDDING_NOT_CONFIGURED,
            "未配置 Embedding 服务，请设置 EMBEDDING_BASE_URL、EMBEDDING_API_KEY 与 EMBEDDING_MODEL，或在模型市场配置向量模型",
            http_status=400,
        )
    return model_name, base_url, api_key


def embedding_available(embedding_config: Optional[Dict[str, Any]] = None) -> bool:
    """判断在当前 Embedding 配置下向量模型是否可用（仅做参数解析，不发起请求）。

    参数：
        embedding_config: 可选向量模型配置。

    返回：
        True 表示可解析出完整参数；False 表示会抛出未配置错误。
    """
    try:
        _resolve_embedding(embedding_config)
        return True
    except AIError:
        return False


async def embed_texts(
    texts: List[str],
    embedding_config: Optional[Dict[str, Any]] = None,
) -> List[List[float]]:
    """批量将文本向量化。

    参数：
        texts: 待向量化文本列表；为空时直接返回空列表（不发起网络调用）。
        embedding_config: 可选向量模型配置。

    返回：
        与输入文本一一对应的向量列表，每个向量为浮点数列表。

    异常：
        AIError: 向量模型未配置（60002）或调用失败（60003，HTTP 502）。
    """
    model_name, api_base, api_key = _resolve_embedding(embedding_config)
    if not texts:
        return []
    try:
        response = await litellm.aembedding(
            model=model_name,
            api_base=api_base,
            api_key=api_key,
            input=texts,
        )
        # 兼容对象属性与字典两种响应结构
        data = response.data if hasattr(response, "data") else response["data"]
        vectors: List[List[float]] = []
        for item in data:
            if isinstance(item, dict):
                vectors.append(list(item["embedding"]))
            else:
                vectors.append(list(item.embedding))
        return vectors
    except AIError:
        raise
    except Exception as exc:  # noqa: BLE001
        logger.exception("Embedding call failed")
        raise AIError(ERR_MODEL_CALL_FAILED, f"Embedding 调用失败：{exc}", http_status=502) from exc


def parse_json_object(text: str) -> Dict[str, Any]:
    """从模型输出中稳健提取 JSON 对象。

    处理步骤：
    1. 去除首尾空白；若包裹在 Markdown 代码块（```json ... ```）中则剥离围栏；
    2. 直接尝试 ``json.loads``，成功且为 dict 则返回；
    3. 否则用正则匹配首个 ``{...}`` 片段再次尝试解析；
    4. 仍失败则抛出模型调用失败错误。

    参数：
        text: 模型返回的原始文本。

    返回：
        解析得到的 JSON 对象字典。

    异常：
        AIError: 无法解析为 JSON 对象时抛出 ERR_MODEL_CALL_FAILED（HTTP 502）。
    """
    cleaned = (text or "").strip()
    # 剥离 Markdown 代码块围栏（如 ```json ... ```）
    if cleaned.startswith("```"):
        cleaned = re.sub(r"^```[a-zA-Z]*\s*", "", cleaned)
        cleaned = re.sub(r"\s*```$", "", cleaned)
    try:
        data = json.loads(cleaned)
        if isinstance(data, dict):
            return data
    except Exception:  # noqa: BLE001
        pass
    # 兜底：从文本中截取最外层大括号片段尝试解析
    match = re.search(r"\{[\s\S]*\}", cleaned)
    if match:
        try:
            data = json.loads(match.group(0))
            if isinstance(data, dict):
                return data
        except Exception:  # noqa: BLE001
            pass
    raise AIError(ERR_MODEL_CALL_FAILED, "模型返回内容不是合法 JSON，请重试", http_status=502)
