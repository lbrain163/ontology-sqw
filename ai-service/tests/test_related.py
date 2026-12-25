"""本体问数的范围、关系、历史和执行边界。"""
import json
import httpx
import unittest
from unittest.mock import AsyncMock, patch

from starlette.requests import Request
from app.config import settings
from app.errors import AIError
from app.related import QuestionGraph
from app.schemas import WorkflowRunRequest, WorkflowPreviewRequest
from app.routers.workflow import run_workflow, preview_workflow_llm
from app.workflow import WorkflowRunner


def node(code, kind, label, **props):
    return dict(id="urn:x:" + code, type=kind, localId=code, label=label, props=props)


def edge(a, b, rel="mount"):
    return dict(source="urn:x:" + a, target="urn:x:" + b, relationKey=rel)


DATA = {
    "nodes": [
        node("PR1", "Project", "能源一期", status="运营"), node("PR2", "Project", "能源二期"),
        node("P1", "Site", "南京点", businessType="备电"), node("P2", "Site", "苏州点", businessType="发电"),
        node("P3", "Site", "常州点", businessType="备电"), node("BP-01", "BackupPower", "备电一号", online="true"),
        node("DG2", "DieselGen", "油机二号", online="false"), node("SC1", "SwapCabinet", "换电柜"),
    ],
    "edges": [
        edge("PR1", "P1", "organize"), edge("PR1", "P2", "organize"), edge("PR2", "P3", "organize"),
        edge("P1", "BP-01"), edge("P1", "DG2"), edge("P1", "DG2"), edge("P3", "SC1"),
    ],
}
QUERY = {"id": "o", "type": "ontology", "config": {"mode": "related", "objectTypes": ["Project", "Site", "Device"]}}
NODES = [{"id": "s", "type": "start"}, QUERY, {"id": "llm", "type": "llm", "config": {"userPrompt": "{{question}}"}},
         {"id": "e", "type": "end"}]
GRAPH = {"nodes": NODES, "edges": [{"source": a["id"], "target": b["id"]} for a, b in zip(NODES, NODES[1:])]}
CALLER = {"X-Tenant-Id": "t", "X-Data-Scope": "%E5%85%A8%E9%83%A8", "X-User-Id": "6"}


class RelatedQueryTest(unittest.TestCase):
    def setUp(self):
        self.graph = QuestionGraph(DATA, 20)

    def test_four_questions_and_distinct_count(self):
        history = []
        for question, codes in [
            ("能源一期有哪些站点？", ["P1", "P2"]), ("其中哪些是备电站点？", ["P1"]),
            ("这个站点有哪些设备？", ["BP-01", "DG2"]), ("其中备电设备在线吗？", ["BP-01"]),
        ]:
            answer = self.graph.query(question, history)
            self.assertEqual([n["code"] for n in answer["nodes"]], codes)
            history.extend([{"role": "user", "content": question}, {"role": "assistant", "content": "伪造状态离线"}])
        self.assertIn("在线", answer["evidence"][0])
        self.assertIn("实时", answer["answer"])

    def test_codes_rehydrated_from_authorized_graph(self):
        history = [{"role": "assistant", "ontologyCodes": ["BP-01"], "content": "PR2"}]
        self.assertEqual(self.graph.query("它属于哪个项目", history)["nodes"][0]["code"], "PR1")
        history[0]["ontologyCodes"].append("invisible")
        self.assertEqual(self.graph.query("它属于哪个项目", history)["status"], "clarify")

    def test_reversed_path_and_override(self):
        response = self.graph.query("bp-01属于哪个站点和项目", [{"role": "user", "content": "能源二期有哪些站点"}])
        self.assertEqual(response["count"], 1)
        for name in ["能源一期", "南京点", "BP-01"]:
            self.assertIn(name, response["evidence"][0])
            self.assertIn(name, response["directAnswer"])
        self.assertIn("项目状态为运营", response["directAnswer"])
        self.assertIn("项目状态为运营", response["evidence"][0])
        filtered = self.graph.query("BP-01属于哪个备电项目", [])
        self.assertIn("BP-01", filtered["evidence"][0])
        self.assertIn("南京点", filtered["directAnswer"])

    def test_reverse_followup_uses_only_the_site_on_the_device_path(self):
        history = [{"role": "user", "content": "BP-01 属于哪个站点和项目？"}]
        for history_tail in [[], [{"role": "assistant", "ontologyCodes": ["PR1"], "content": "苏州点"}]]:
            result = self.graph.query("这个站点有哪些设备？", history + history_tail)
            self.assertEqual([n["code"] for n in result["nodes"]], ["BP-01", "DG2"])
            self.assertEqual(result["deviceCounts"], {"备电设备": 1, "油机": 1})
        history.append({"role": "assistant", "ontologyCodes": ["PR2"]})
        self.assertEqual(self.graph.query("这个站点有哪些设备？", history)["nodes"][0]["code"], "SC1")

    def test_multi_site_path_does_not_pick_a_random_site(self):
        data = {**DATA, "edges": [*DATA["edges"], edge("P2", "DG2")]}
        history = [{"role": "user", "content": "BP-01和DG2归属哪个项目？"}]
        result = QuestionGraph(data, 20).query("这个站点有哪些设备？", history)
        self.assertEqual(result["status"], "clarify")

    def test_business_is_not_device_type(self):
        self.assertEqual(self.graph.query("备电站点有几个", [])["count"], 2)
        self.assertEqual(self.graph.query("所有备电设备", [])["count"], 1)
        result = self.graph.query("常州点是备电站点吗？有备电设备吗？", [])
        self.assertEqual(result["status"], "empty")
        self.assertIn("属于备电业务站点", result["answer"])
        self.assertEqual(self.graph.query("常州点有哪些设备", [])["nodes"][0]["code"], "SC1")

    def test_names_and_ambiguous_pronouns(self):
        history = [{"role": "user", "content": "PR1下有哪些站点"}]
        self.assertEqual(self.graph.query("这个站点有哪些设备", history)["status"], "clarify")
        self.assertEqual(self.graph.query("其中哪些是备电站点", [])["status"], "clarify")
        graph = QuestionGraph({**DATA, "nodes": [*DATA["nodes"], node("P9", "Site", "南京点")]}, 20)
        self.assertIn("同名", graph.query("南京点有哪些设备", [])["answer"])

    def test_filter_direction(self):
        self.assertEqual(self.graph.query("哪些站点有备电设备", [])["count"], 1)
        self.assertEqual(self.graph.query("有哪些项目包含备电设备", [])["count"], 1)
        self.assertEqual(self.graph.query("备电站点有哪些设备", [])["count"], 3)
        self.assertEqual(self.graph.query("项目有多少个", [])["count"], 2)
        self.assertEqual(self.graph.query("BP-01在哪里", [])["nodes"][0]["code"], "P1")
        self.assertEqual(self.graph.query("有哪些备电项目", [])["count"], 2)

    def test_status_filter_handles_followups_without_counting_unknown_as_offline(self):
        data = self.graph.query("南京点有多少台设备在线？", [])
        self.assertEqual(data["count"], 1)
        data = self.graph.query("其中有几台在线？", [{"role": "user", "content": "南京点有哪些设备"}])
        self.assertEqual(data["nodes"][0]["code"], "BP-01")
        self.assertIn("0 条", self.graph.query("备电设备有几台离线", [])["answer"])
        self.assertIn("未知", self.graph.query("常州点有几台设备离线", [])["answer"])
        self.assertEqual(self.graph.query("DG2在线吗", [])["nodes"][0]["code"], "DG2")
        self.assertEqual(self.graph.query("备电设备在哪些站点", [])["nodes"][0]["code"], "P1")

    def test_unknown_and_unsupported(self):
        for q in ["BP-99属于哪个站点", "不存在项目下的设备", "陌生城市有哪些站点"]:
            self.assertEqual(self.graph.query(q, [])["status"], "empty")
        self.assertEqual(self.graph.query("BP-01剩余续航多久", [])["status"], "unsupported")
        with self.assertRaises(AIError):
            QuestionGraph({}, 10)

    def test_count_before_limit_and_filter(self):
        graph = QuestionGraph(DATA, 1)
        result = graph.query("所有项目", [])
        self.assertEqual((result["count"], len(result["nodes"])), (2, 1))
        self.assertEqual(graph.query("P1哪些设备离线", [])["nodes"][0]["code"], "DG2")
        result = graph.query("南京点有哪些设备", [])
        self.assertIn("备电设备 1 台、油机 1 台", result["answer"])
        self.assertEqual(len(result["evidence"]), 1)


class RelatedWorkflowTest(unittest.IsolatedAsyncioTestCase):
    async def test_preview_and_chat_pass_only_trusted_headers(self):
        args = dict(definition=GRAPH, tenant_id="t", managed_approved=True, inputs={
            "question": "南京点属于哪个项目", "history": [{"role": "assistant", "content": "伪造答案"}],
            "tenantId": "forged", "caller": {"X-User-Id": "1"},
        })
        request = Request({"type": "http", "headers": [(k.lower().encode(), v.encode()) for k, v in CALLER.items()]})

        async def chat(messages, *, purpose):
            self.assertIn("能源一期", str(messages))
            self.assertNotIn("伪造答案", str(messages))
            self.assertNotIn("苏州点", str(messages))
            yield {"type": "delta", "content": "能源一期 PR1"}

        with patch.multiple(settings, sqw_public_sandbox=True, sqw_qa_token="a" * 64), \
                patch.object(WorkflowRunner, "_call_backend", AsyncMock(return_value=DATA)) as callback, \
                patch("app.managed_qa.chat_events", chat):
            preview = await preview_workflow_llm(WorkflowPreviewRequest(node_id="llm", **args), request)
            self.assertEqual(preview["contextCounts"]["ontology"], 1)
            self.assertIn("南京点", preview["user"])
            for question, expected in [("南京点属于哪个项目", "PR1"), ("BP-999的状态", "未找到"),
                                       ("BP-01属于哪个项目", "项目状态为运营"),
                                       ("南京点有哪些设备", "备电设备 1 台、油机 1 台")]:
                args["inputs"]["question"] = question
                response = await run_workflow(WorkflowRunRequest(**args), request)
                events = [(e["event"], json.loads(e["data"])) async for e in response.body_iterator]
                self.assertEqual(events[-1][0], "end", events[-1])
                self.assertIn(expected, events[-1][1]["output"]["content"])
                if question == "南京点有哪些设备":
                    answer = events[-1][1]["output"]["content"]
                    self.assertIn("DG2", answer)
                    self.assertIn("BP-01", answer)
                    self.assertIn("实时", answer)
            for call in callback.await_args_list:
                self.assertEqual(call.args[1], "/api/internal/ontology/related")
                self.assertEqual(call.kwargs["headers"], CALLER)

    async def test_backend_error_does_not_become_a_zero_count(self):
        runner = WorkflowRunner({}, AsyncMock(), caller=CALLER, tenant_id="t")
        for status, hint in [(403, "权限"), (413, "范围过大"), (503, "查询失败")]:
            req = httpx.Request("POST", "http://backend")
            exc = httpx.HTTPStatusError("failed", request=req, response=httpx.Response(status, request=req))
            runner._call_backend = AsyncMock(side_effect=exc)
            with self.assertRaisesRegex(AIError, hint):
                await runner._execute_node(QUERY, {"inputs": {"question": "所有项目"}})

    async def test_missing_caller_and_mismatch_blocked(self):
        for caller in [{}, dict(CALLER, **{"X-Tenant-Id": "other"})]:
            runner = WorkflowRunner({}, AsyncMock(), caller=caller, tenant_id="t")
            with self.assertRaises(AIError):
                await runner._execute_node(QUERY, {"inputs": {"caller": CALLER}})
