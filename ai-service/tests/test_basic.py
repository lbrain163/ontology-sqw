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
        text = "".join(
            item.decode() if isinstance(item, bytes) else (item.get("data", "") if isinstance(item, dict) else str(item))
            for item in chunks
        )
        assert "start" in text
        assert "error" in text
        assert str(ERR_LLM_NOT_CONFIGURED) in text
    finally:
        settings.llm_api_key = original_key
