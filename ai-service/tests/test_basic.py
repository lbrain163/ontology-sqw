import asyncio
import json

from app.config import settings
from app.errors import ERR_LLM_NOT_CONFIGURED
from app.llm import parse_json_object
from app.routers.chat import chat
from app.schemas import ChatRequest


def test_parse_json_object():
    assert parse_json_object('```json\n{"a": 1}\n```') == {"a": 1}
    assert parse_json_object('前缀 {"b": [1, 2]} 后缀') == {"b": [1, 2]}


def test_missing_llm_returns_6xxxx_error():
    original_key = settings.llm_api_key
    settings.llm_api_key = ""
    try:
        response = asyncio.run(chat(ChatRequest(prompt="你好")))
        chunks = []

        async def collect():
            async for item in response.body_iterator:
                chunks.append(item)

        asyncio.run(collect())
        # body_iterator 返回未序列化的 SSE 事件，事件名与数据是两个独立字段。
        assert [item["event"] for item in chunks] == ["start", "error"]
        assert json.loads(chunks[-1]["data"])["code"] == ERR_LLM_NOT_CONFIGURED
    finally:
        settings.llm_api_key = original_key
