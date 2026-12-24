"""工作流本体节点与 Prompt 预览上下文注入的回归测试。"""

import unittest
from unittest.mock import AsyncMock, MagicMock, patch

from app.workflow import WorkflowRunner, preview_llm_node


class WorkflowOntologyTests(unittest.IsolatedAsyncioTestCase):
    def test_format_ontology_block_supports_sparql_rows(self):
        """SPARQL 模式只输出 rows 三元组时，也应能格式化出本体上下文文本。"""
        text, count = WorkflowRunner._format_ontology_block(
            {"mode": "sparql", "rows": [{"s": "urn:ontology:class:StorageCabinet", "p": "rdfs:label", "o": "储能柜"}]}
        )
        self.assertEqual(count, 1)
        self.assertIn("储能柜", text)

    async def test_call_backend_unwraps_api_envelope(self):
        """_call_backend 应解包后端 {code,message,data} 统一响应，返回 data 字段。"""
        runner = WorkflowRunner({}, AsyncMock())
        response = MagicMock()
        response.json.return_value = {"code": 0, "message": "success", "data": {"rows": [{"s": "a"}]}}
        client = AsyncMock()
        client.__aenter__.return_value = client
        client.request.return_value = response
        with patch("app.workflow.httpx.AsyncClient", return_value=client):
            data = await runner._call_backend("POST", "/api/graph/sparql", json={})
        self.assertEqual(data, {"rows": [{"s": "a"}]})

    async def test_ontology_match_node_uses_unwrapped_response(self):
        """本体匹配节点应读取解包后的 objectTypes，而不是始终得到空列表。"""
        runner = WorkflowRunner({}, AsyncMock())
        runner._call_backend = AsyncMock(
            return_value={"objectTypes": [{"code": "StorageCabinet", "name": "储能柜"}], "nodes": []}
        )
        output, _ = await runner._execute_node(
            {"id": "o", "type": "ontology", "config": {"mode": "match", "keyword": "储能柜"}},
            {"inputs": {"question": "储能柜过温告警如何处理"}},
        )
        self.assertEqual(output["count"], 1)
        self.assertEqual(output["objectTypes"][0]["code"], "StorageCabinet")

    async def test_preview_injects_ontology_block_from_sparql_rows(self):
        """Prompt 预览应把上游本体节点的 SPARQL rows 注入到 User 消息与上下文统计中。"""
        definition = {
            "nodes": [
                {"id": "s", "type": "start", "label": "开始", "config": {}},
                {
                    "id": "o",
                    "type": "ontology",
                    "label": "本体匹配",
                    "config": {"sparql": "SELECT ?s ?p ?o WHERE { ?s ?p ?o } LIMIT 1"},
                },
                {
                    "id": "l",
                    "type": "llm",
                    "label": "LLM",
                    "config": {"systemPrompt": "你是助手", "userPrompt": "问题：{{question}}"},
                },
                {"id": "e", "type": "end", "label": "结束", "config": {}},
            ],
            "edges": [
                {"source": "s", "target": "o"},
                {"source": "o", "target": "l"},
                {"source": "l", "target": "e"},
            ],
        }
        rows = [{"s": "urn:ontology:class:StorageCabinet", "p": "rdfs:label", "o": "储能柜"}]
        with patch.object(WorkflowRunner, "_call_backend", new=AsyncMock(return_value={"rows": rows})):
            result = await preview_llm_node(definition, "l", {"question": "储能柜告警如何处理"})
        self.assertEqual(result["contextCounts"]["ontology"], 1)
        self.assertIn("【本体匹配结果】", result["user"])
        self.assertIn("储能柜", result["user"])
