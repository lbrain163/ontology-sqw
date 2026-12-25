"""工作流 Skill 节点按配置绑定 Skill 的回归测试。"""

import unittest
from unittest.mock import AsyncMock

from app.workflow import WorkflowRunner, preview_llm_node


def _skill(skill_id: int, name: str, trigger: str, prompt: str) -> dict:
    """构造一条 Skill 配置，字段与后端 agent_skill 解析结果保持一致。"""
    return {
        "id": skill_id,
        "name": name,
        "trigger": trigger,
        "prompt": prompt,
        "tools": "",
        "on": True,
        "priority": 0,
        "minScore": None,
    }


class WorkflowSkillBindingTests(unittest.IsolatedAsyncioTestCase):
    async def test_skill_node_uses_explicit_config_skills_only(self):
        """Skill 节点配置了 config.skills 时，只匹配所选 Skill，忽略 inputs.skills 里的全局 Skills。"""
        runner = WorkflowRunner({}, AsyncMock())
        selected = _skill(1, "告警诊断 Skill", "告警", "告警处理提示词")
        other_selected = _skill(2, "预测 Skill", "预测", "预测提示词")
        global_skill = _skill(3, "全局告警 Skill", "告警", "全局告警提示词")
        output, _ = await runner._execute_node(
            {"id": "s1", "type": "skill", "config": {"skills": [selected, other_selected]}},
            {"inputs": {"question": "储能告警如何处理", "skills": [global_skill]}},
        )
        self.assertEqual(output["count"], 1)
        self.assertEqual([m["id"] for m in output["matched"]], [1])
        # 新增 matched_skills 输出，供 LLM 节点上下文来源统计与变量覆盖
        self.assertEqual([m["id"] for m in output["matched_skills"]], [1])
        self.assertIn("告警处理提示词", output["skill_prompt"])
        self.assertNotIn("全局告警提示词", output["skill_prompt"])

    async def test_preview_injects_only_selected_skill(self):
        """Prompt 预览只注入 Skill 节点绑定的 Skill，不引入 inputs.skills 中的其他 Skills。"""
        selected = _skill(1, "告警诊断 Skill", "告警", "告警处理提示词")
        global_skill = _skill(3, "全局告警 Skill", "告警", "全局告警提示词")
        definition = {
            "nodes": [
                {"id": "start1", "type": "start", "label": "开始", "config": {}},
                {"id": "s1", "type": "skill", "label": "Skill 注入", "config": {"skills": [selected]}},
                {"id": "llm1", "type": "llm", "label": "LLM", "config": {"systemPrompt": "你是助手", "userPrompt": "问题：{{question}}"}},
                {"id": "end1", "type": "end", "label": "结束", "config": {}},
            ],
            "edges": [
                {"source": "start1", "target": "s1"},
                {"source": "s1", "target": "llm1"},
                {"source": "llm1", "target": "end1"},
            ],
        }
        result = await preview_llm_node(
            definition,
            "llm1",
            {"question": "储能告警如何处理", "skills": [global_skill]},
        )
        self.assertEqual(result["contextCounts"]["skill"], 1)
        self.assertIn("【已命中 Skills】", result["system"])
        self.assertIn("告警处理提示词", result["system"])
        self.assertNotIn("全局告警提示词", result["system"])

    async def test_preview_shows_zero_skill_source_when_no_hit(self):
        """Skill 节点绑定了 Skill 但未命中时，预览仍展示 Skill 来源且命中数为 0。"""
        selected = _skill(2, "预测 Skill", "预测", "预测提示词")
        definition = {
            "nodes": [
                {"id": "start1", "type": "start", "label": "开始", "config": {}},
                {"id": "s1", "type": "skill", "label": "Skill 注入", "config": {"skills": [selected]}},
                {"id": "llm1", "type": "llm", "label": "LLM", "config": {"systemPrompt": "你是助手", "userPrompt": "问题：{{question}}"}},
                {"id": "end1", "type": "end", "label": "结束", "config": {}},
            ],
            "edges": [
                {"source": "start1", "target": "s1"},
                {"source": "s1", "target": "llm1"},
                {"source": "llm1", "target": "end1"},
            ],
        }
        result = await preview_llm_node(definition, "llm1", {"question": "储能告警如何处理"})
        skill_sources = [s for s in result["contextSources"] if s.get("nodeType") == "skill"]
        self.assertEqual(len(skill_sources), 1)
        self.assertEqual(skill_sources[0]["count"], 0)
        self.assertTrue(skill_sources[0]["enabled"])
        self.assertNotIn("【已命中 Skills】", result["system"])

    async def test_empty_config_skills_never_falls_back_to_global(self):
        """P0-04：节点 config.skills 为空数组表示「不绑定任何 Skill」，不得回退到 inputs.skills 的全局 Skills。"""
        runner = WorkflowRunner({}, AsyncMock())
        global_skill = _skill(3, "全局告警 Skill", "告警", "全局告警提示词")
        output, _ = await runner._execute_node(
            {"id": "s1", "type": "skill", "config": {"skills": []}},
            {"inputs": {"question": "储能告警如何处理", "skills": [global_skill]}},
        )
        self.assertEqual(output["count"], 0)
        self.assertEqual(output["matched"], [])
        self.assertEqual(output["skill_prompt"], "")

    async def test_missing_config_skills_keeps_legacy_inputs_fallback(self):
        """兼容旧图：Skill 节点完全没有配置 skills 字段时，仍沿用入口传入的 inputs.skills。"""
        runner = WorkflowRunner({}, AsyncMock())
        global_skill = _skill(3, "全局告警 Skill", "告警", "全局告警提示词")
        output, _ = await runner._execute_node(
            {"id": "s1", "type": "skill", "config": {}},
            {"inputs": {"question": "储能告警如何处理", "skills": [global_skill]}},
        )
        self.assertEqual(output["count"], 1)
        self.assertEqual([m["id"] for m in output["matched"]], [3])
        self.assertIn("全局告警提示词", output["skill_prompt"])

    async def test_preview_empty_bound_skill_does_not_inject_global(self):
        """P0-04：预览路径下，Skill 节点未绑定（skills=[]）时不注入全局 Skills。"""
        global_skill = _skill(3, "全局告警 Skill", "告警", "全局告警提示词")
        definition = {
            "nodes": [
                {"id": "start1", "type": "start", "label": "开始", "config": {}},
                {"id": "s1", "type": "skill", "label": "Skill 注入", "config": {"skills": []}},
                {"id": "llm1", "type": "llm", "label": "LLM", "config": {"systemPrompt": "你是助手", "userPrompt": "问题：{{question}}"}},
                {"id": "end1", "type": "end", "label": "结束", "config": {}},
            ],
            "edges": [
                {"source": "start1", "target": "s1"},
                {"source": "s1", "target": "llm1"},
                {"source": "llm1", "target": "end1"},
            ],
        }
        result = await preview_llm_node(
            definition,
            "llm1",
            {"question": "储能告警如何处理", "skills": [global_skill]},
        )
        self.assertEqual(result["contextCounts"]["skill"], 0)
        self.assertNotIn("【已命中 Skills】", result["system"])
        self.assertNotIn("全局告警提示词", result["system"])
