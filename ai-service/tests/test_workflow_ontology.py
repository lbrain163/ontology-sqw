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

    def test_format_ontology_block_includes_instance_props_and_edges(self):
        """动态本体检索结果应把实例属性与实例关系一并注入上下文，而不仅输出 label/type。"""
        out = {
            "mode": "match",
            "objectTypes": [
                {"code": "ChargePile", "name": "充电桩", "attributes": [{"name": "编号"}]},
            ],
            "nodes": [
                {
                    "nodeUri": "urn:ontology:abox:default:CP-9001",
                    "nodeType": "ChargePile",
                    "nodeTypeName": "充电桩",
                    "label": "CP-9001",
                    "props": {"status": "运行中", "code": "CP-9001"},
                    "matched": True,
                },
                {
                    "nodeUri": "urn:ontology:abox:default:CO-9001",
                    "nodeType": "ChargeOrder",
                    "nodeTypeName": "充电订单",
                    "label": "CO-9001",
                    "props": {"amount": "88.5", "status": "已完成"},
                    "matched": False,
                },
            ],
            "edges": [
                {
                    "source": "urn:ontology:abox:default:CP-9001",
                    "target": "urn:ontology:abox:default:CO-9001",
                    "sourceLabel": "CP-9001",
                    "targetLabel": "CO-9001",
                    "label": "产生订单",
                },
            ],
        }
        text, count = WorkflowRunner._format_ontology_block(out)
        # 1 个对象类型 + 2 个实例 + 1 条关系 = 4 条上下文
        self.assertEqual(count, 4)
        self.assertIn("对象：充电桩（ChargePile）", text)
        self.assertIn("实例：CP-9001（充电桩）", text)
        self.assertIn("status=运行中", text)
        self.assertIn("（关联实例）", text)
        self.assertIn("关系：CP-9001 -[产生订单]-> CO-9001", text)

    def test_format_ontology_block_marks_derived_props(self):
        """规则推导属性 derivedProps 应进入上下文并标注（规则推导），便于模型把它当作推理证据。"""
        out = {
            "mode": "match",
            "objectTypes": [],
            "nodes": [
                {
                    "nodeUri": "urn:ontology:abox:default:P-001",
                    "nodeType": "Project",
                    "nodeTypeName": "项目",
                    "label": "P-001",
                    "props": {"code": "P-001"},
                    "derivedProps": {"status": "运营中"},
                    "matched": True,
                }
            ],
            "edges": [],
        }
        text, count = WorkflowRunner._format_ontology_block(out)
        self.assertEqual(count, 1)
        self.assertIn("status=运营中（规则推导）", text)

    async def test_ontology_match_node_passes_edges_and_matched_terms(self):
        """本体匹配节点应透传动态检索返回的 edges 与 matchedTerms，支持关联证据回答。"""
        runner = WorkflowRunner({}, AsyncMock())
        runner._call_backend = AsyncMock(
            return_value={
                "objectTypes": [{"code": "ChargePile", "name": "充电桩"}],
                "nodes": [{"label": "CP-9001"}],
                "edges": [{"source": "u1", "target": "u2", "label": "产生订单"}],
                "matchedTerms": ["cp-9001", "充电订单"],
                "scopeCounts": [{"code": "ChargePile", "name": "充电桩", "count": 3}],
                "instanceTotal": 3,
            }
        )
        output, _ = await runner._execute_node(
            {"id": "o", "type": "ontology", "config": {"mode": "match", "keyword": "{{question}}"}},
            {"inputs": {"question": "CP-9001 产生了哪张充电订单？"}},
        )
        self.assertEqual(output["count"], 2)
        self.assertEqual(output["edges"][0]["label"], "产生订单")
        self.assertEqual(output["matchedTerms"], ["cp-9001", "充电订单"])
        # 显式勾选对象类型后的全量实例统计应透传，供 LLM 回答“一共有多少个”
        self.assertEqual(output["scopeCounts"][0]["count"], 3)
        self.assertEqual(output["instanceTotal"], 3)
        # 兼容旧模板引用 rows
        self.assertEqual(output["rows"], output["nodes"])

    def test_format_ontology_block_includes_scope_counts(self):
        """勾选对象类型后的全量统计应注入上下文，即使实例只展示前几条也能准确回答数量。"""
        out = {
            "mode": "match",
            "objectTypes": [{"code": "ChargePile", "name": "充电桩"}],
            "nodes": [
                {
                    "nodeUri": "urn:ontology:abox:default:CP-9001",
                    "nodeType": "ChargePile",
                    "nodeTypeName": "充电桩",
                    "label": "CP-9001",
                    "props": {"code": "CP-9001"},
                    "matched": True,
                }
            ],
            "edges": [],
            "scopeCounts": [{"code": "ChargePile", "name": "充电桩", "count": 200}],
            "instanceTotal": 200,
        }
        text, count = WorkflowRunner._format_ontology_block(out)
        # 1 个对象类型 + 1 条对象实例统计 + 1 条统计口径说明 + 1 条范围总数 + 1 个实例 = 5 条上下文
        self.assertEqual(count, 5)
        self.assertIn("对象实例统计：充电桩（ChargePile）：200 个", text)
        self.assertIn("所选范围实例总数：200", text)
        # 统计口径说明：泛称（设备/站点）需合并名称包含该词的其它对象类型，避免只统计同名单一类型而少算
        self.assertIn("统计口径：", text)
        self.assertIn("合并所有名称包含该词的已勾选对象类型", text)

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
