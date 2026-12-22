"""Skill 匹配器单元测试（Phase 1）。

覆盖范围：
- 文本规范化与分词：全角/大小写/分隔符等价、英文词边界、停用词不影响正常词；
- trigger 语法：``|`` 严格 OR、引号精确短语、旧字段名 triggerCond / trigger_cond；
- 打分：单 Skill 强关键词命中、泛化弱词不误触发、覆盖率与阈值、priority 平局排序；
- TopK 截断、冲突收敛、同名/同 prompt 去重；
- 边界：空问题、空 trigger、禁用 Skill、非法配置、超长问题截断。
"""

import json
import os
import tempfile

from app.skill_matcher import (
    evaluate_skills,
    match_skills_scored,
    normalize_text,
    tokenize,
)


def _skill(**overrides):
    """构造一个默认启用、字段完整的 Skill 配置，便于各用例覆盖字段。"""
    base = {
        "id": 1,
        "name": "测试 Skill",
        "trigger": "告警",
        "prompt": "你是一个测试 Skill，请按规则回答。",
        "tools": "",
        "enabled": True,
    }
    base.update(overrides)
    return base


def test_normalize_and_tokenize_equivalence():
    # 全角、大小写、连字符/下划线统一
    assert normalize_text("ＰＶ＿００８８") == "pv 0088"
    assert normalize_text("  PV-0088  ") == "pv 0088"
    assert tokenize("PV_0088") == ["pv", "0088"]

    # 同一 Skill 对 pv-0088 / PV_0088 / pv 0088 均应命中
    skill = _skill(trigger="pv-0088", prompt="查询光伏点位")
    for question in ("查看 pv-0088 的状态", "查看 PV_0088 的状态", "查看 pv 0088 的状态"):
        matched = match_skills_scored(question, [skill])
        assert len(matched) == 1, question
        assert matched[0]["matchedBy"][0]["type"] == "phrase"

    # 连写形式 pv0088 不应命中 pv-0088（ASCII 词边界）
    assert match_skills_scored("查看 PV0088 的状态", [skill]) == []


def test_ascii_word_boundary_avoids_false_positive():
    skill = _skill(trigger="ess", prompt="储能系统问答")
    # ess 不能命中 address / processing 中的子串
    assert match_skills_scored("address processing", [skill]) == []
    # 独立单词 ess 可以命中
    matched = match_skills_scored("查看 ess 告警", [skill])
    assert len(matched) == 1
    assert matched[0]["score"] >= 1.2


def test_single_skill_keyword_hit_above_threshold():
    skill = _skill(
        id=1,
        name="设备诊断",
        trigger="当用户询问设备告警时",
        prompt="请按设备告警诊断流程回答。",
        tools="知识检索、本体",
    )
    matched = match_skills_scored("储能柜有哪些告警？", [skill])
    assert len(matched) == 1
    item = matched[0]
    assert item["score"] >= 1.2
    assert item["rank"] == 1
    # 命中证据中应包含“告警”关键词
    keyword_terms = [r["term"] for r in item["matchedBy"] if r["type"] == "keyword"]
    assert "告警" in keyword_terms


def test_generic_weak_token_does_not_trigger_alone():
    # 5 个 Skill：4 个含“数据分析/分析”，1 个含“告警分析”
    skills = [
        _skill(id=1, name="数据分析", trigger="数据分析", prompt="A"),
        _skill(id=2, name="统计报表", trigger="分析|统计", prompt="B"),
        _skill(id=3, name="预测分析", trigger="预测|分析", prompt="C"),
        _skill(id=4, name="评估分析", trigger="评估|分析", prompt="D"),
        _skill(id=5, name="告警分析", trigger="告警分析", prompt="E"),
    ]
    # “分析”属于弱词，单独出现不应触发任何 Skill
    assert match_skills_scored("分析一下本月发电量", skills) == []

    # 具体的“告警”仍能触发“告警分析”
    matched = match_skills_scored("储能柜有哪些告警？", skills)
    assert [m["skill"]["name"] for m in matched] == ["告警分析"]


def test_strict_or_and_quoted_phrase():
    quoted_skill = _skill(
        id=1,
        name="故障诊断",
        trigger='"设备诊断"|"故障排查"',
        prompt="故障诊断流程",
    )
    # 引号短语只做精确短语匹配，不再回退二元组：“设备故障”不命中
    assert match_skills_scored("设备故障怎么处理", [quoted_skill]) == []
    matched = match_skills_scored("请帮我做故障排查", [quoted_skill])
    assert len(matched) == 1
    assert matched[0]["matchedBy"][0]["type"] == "phrase"
    assert matched[0]["matchedBy"][0]["term"] == "故障排查"

    # 未加引号的旧格式仍拆关键词，允许“设备”“故障”命中
    legacy_skill = _skill(
        id=2,
        name="故障诊断旧格式",
        trigger="设备诊断|故障排查",
        prompt="故障诊断流程",
    )
    assert len(match_skills_scored("设备故障怎么处理", [legacy_skill])) == 1


def test_topk_ranking_dedupe_and_conflict():
    skills = [
        _skill(id=1, name="A", trigger='"告警分析"', prompt="A 提示词"),
        _skill(id=2, name="B", trigger="告警排查|设备", prompt="B 提示词"),
        _skill(id=3, name="C", trigger="告警", prompt="C 提示词"),
    ]
    # 默认 TopK=2，按分数降序且 rank 连续
    matched = match_skills_scored("请做告警分析", skills)
    assert 1 <= len(matched) <= 2
    assert [m["rank"] for m in matched] == list(range(1, len(matched) + 1))
    assert all(matched[i]["score"] >= matched[i + 1]["score"] for i in range(len(matched) - 1))

    # 显式 max_hits=1 只返回最高分
    top1 = match_skills_scored("请做告警分析", skills, max_hits=1)
    assert len(top1) == 1
    assert top1[0]["skill"]["name"] == "A"

    # 冲突收敛：Top1 短语命中 3.0，Top2 明显落后时只保留 Top1
    conflict_skills = [
        _skill(id=1, name="A", trigger='"告警分析"', prompt="A 提示词"),
        _skill(id=2, name="B", trigger="告警排查|设备", prompt="B 提示词"),
    ]
    conflict = match_skills_scored("请做告警分析", conflict_skills, max_hits=2)
    assert len(conflict) == 1
    assert conflict[0]["skill"]["name"] == "A"

    # 同 prompt 去重：只保留分数更高的一项
    dup_skills = [
        _skill(id=1, name="告警一", trigger="告警分析", prompt="相同提示词"),
        _skill(id=2, name="告警二", trigger="告警", prompt="相同提示词"),
    ]
    deduped = match_skills_scored("储能柜告警分析", dup_skills, max_hits=5)
    assert len(deduped) == 1


def test_priority_and_min_score():
    # Skill 级 min_score 过滤
    strict = _skill(id=1, name="严格", trigger="告警", prompt="A", min_score=5.0)
    assert match_skills_scored("告警", [strict]) == []
    # 函数参数 min_score 全局覆盖
    assert match_skills_scored("告警", [_skill(id=1, name="A", prompt="A")], min_score=100.0) == []

    # 同分时 priority 高的排在前面
    skills = [
        _skill(id=1, name="低优先级", trigger="告警", prompt="A", priority=0),
        _skill(id=2, name="高优先级", trigger="告警", prompt="B", priority=10),
    ]
    matched = match_skills_scored("告警", skills)
    assert [m["skill"]["name"] for m in matched] == ["高优先级", "低优先级"]
    assert matched[0]["priority"] == 10


def test_disabled_and_edge_inputs():
    # 禁用 Skill 被跳过；字段缺省视为启用
    skills = [
        _skill(id=1, name="禁用一", enabled=False),
        _skill(id=2, name="禁用二", on=False),
        {"id": 3, "name": "启用缺省", "trigger": "告警", "prompt": "P"},
        "非法项",
        None,
    ]
    matched = match_skills_scored("告警", skills)
    assert [m["skill"]["name"] for m in matched] == ["启用缺省"]

    # 空问题 / 空触发条件 / 空列表
    assert match_skills_scored("", [_skill()]) == []
    assert match_skills_scored("告警", [_skill(trigger="")]) == []
    assert match_skills_scored("告警", None) == []

    # 兼容 triggerCond / trigger_cond 字段名
    cond_skill = {"id": 1, "name": "字段兼容", "triggerCond": "告警", "prompt": "P"}
    assert len(match_skills_scored("告警", [cond_skill])) == 1
    cond_skill2 = {"id": 2, "name": "字段兼容2", "trigger_cond": "告警", "prompt": "Q"}
    assert len(match_skills_scored("告警", [cond_skill2])) == 1

    # 超长问题截断到 2000 字：截断后的部分不参与匹配
    long_prefix = "告警" + "啊" * 2500
    assert len(match_skills_scored(long_prefix, [_skill(trigger='"告警"', prompt="P")])) == 1
    long_suffix = "啊" * 2500 + "告警"
    assert match_skills_scored(long_suffix, [_skill(trigger='"告警"', prompt="P")]) == []

    # 结果结构字段完整
    result = match_skills_scored("告警", [_skill(trigger='"告警"', prompt="P")])[0]
    assert set(result.keys()) >= {"skill", "score", "matchedBy", "priority", "rank"}
    evidence = result["matchedBy"][0]
    assert set(evidence.keys()) >= {"type", "term", "weight"}


def test_json_trigger_any_all_none_and_regex():
    # 通过 json.dumps 生成合法 JSON 字符串，模拟后端/前端保存的 trigger
    trigger = json.dumps(
        {
            "any": ["诊断", "排查"],
            "all": ["储能"],
            "none": ["预测"],
            "regex": [r"告警编号\s*[:：]?\s*\d+"],
        },
        ensure_ascii=False,
    )
    skill = _skill(id=1, name="储能诊断", trigger=trigger, prompt="P")
    # any + all 同时满足
    assert len(match_skills_scored("储能柜诊断", [skill])) == 1
    # all 缺失：即使 any 命中也不匹配
    assert match_skills_scored("光伏诊断", [skill]) == []
    # none 命中：即使 any/all 满足也排除
    assert match_skills_scored("储能预测诊断", [skill]) == []
    # 正则命中：any 未命中但 regex 命中，仍算有效证据
    matched = match_skills_scored("储能告警编号：1024", [skill])
    assert len(matched) == 1
    assert any(r["type"] == "regex" for r in matched[0]["matchedBy"])
    # 正则不命中
    assert match_skills_scored("储能告警编号：A-1024", [skill]) == []

    # /pattern/ 包裹写法与大小写不敏感
    wrapped_trigger = json.dumps({"regex": ["/ALARM-\\d+/"]})
    wrapped = _skill(id=2, name="正则包裹", trigger=wrapped_trigger, prompt="Q")
    assert len(match_skills_scored("alarm-88", [wrapped])) == 1

    # 非法 JSON 回退文本解析不抛异常；非法正则被忽略
    bad_json = _skill(id=3, name="坏JSON", trigger='{"any":', prompt="P")
    assert isinstance(match_skills_scored("告警", [bad_json]), list)
    bad_regex = _skill(id=4, name="坏正则", trigger='{"regex":["[unclosed"]}', prompt="Q")
    assert match_skills_scored("告警", [bad_regex]) == []


def test_synonyms_expansion_and_hot_reload():
    skill = _skill(id=1, name="告警分析", trigger="告警", prompt="P")
    # 默认同义词表：告警 → 报警
    matched = match_skills_scored("储能柜有报警吗", [skill])
    assert len(matched) == 1
    evidence = matched[0]["matchedBy"][0]
    assert evidence["term"] == "告警"
    assert evidence.get("via") == "报警"

    # 关闭同义词开关后只做字面匹配
    os.environ["SKILL_SYNONYMS_ENABLED"] = "false"
    try:
        assert match_skills_scored("储能柜有报警吗", [skill]) == []
    finally:
        os.environ.pop("SKILL_SYNONYMS_ENABLED", None)

    # 热加载：指向临时同义词文件，文件内容变化后自动生效
    old_path = os.environ.get("SKILL_SYNONYM_PATH")
    with tempfile.TemporaryDirectory() as td:
        path = os.path.join(td, "synonyms.json")
        with open(path, "w", encoding="utf-8") as fp:
            json.dump({"告警": ["报警"]}, fp, ensure_ascii=False)
        os.environ["SKILL_SYNONYM_PATH"] = path
        try:
            assert len(match_skills_scored("有报警吗", [skill])) == 1
            with open(path, "w", encoding="utf-8") as fp:
                json.dump({"告警": ["异常", "alarm"]}, fp, ensure_ascii=False)
            assert match_skills_scored("有报警吗", [skill]) == []
            assert len(match_skills_scored("有异常吗", [skill])) == 1
        finally:
            if old_path is None:
                os.environ.pop("SKILL_SYNONYM_PATH", None)
            else:
                os.environ["SKILL_SYNONYM_PATH"] = old_path


def test_evaluate_skills_diagnostics():
    skills = [
        _skill(id=1, name="命中", trigger="告警", prompt="P1"),
        _skill(id=2, name="低分", trigger="分析", prompt="P2"),
        _skill(id=3, name="禁用", trigger="告警", prompt="P3", enabled=False),
        _skill(id=4, name="被none排除", trigger='{"any":["告警"],"none":["预测"]}', prompt="P4"),
        _skill(id=5, name="阈值", trigger="告警", prompt="P5", min_score=5.0),
        _skill(id=6, name="缺all", trigger='{"any":["告警"],"all":["充电桩"]}', prompt="P6"),
    ]
    result = evaluate_skills("储能柜有哪些告警预测", skills)
    assert [m["skill"]["name"] for m in result["matched"]] == ["命中"]
    reasons = {d["skill"]["name"]: d["reason"] for d in result["details"]}
    assert reasons["命中"] == ""
    assert reasons["低分"] == "no_evidence"
    assert reasons["禁用"] == "disabled"
    assert reasons["被none排除"] == "none"
    assert reasons["阈值"] == "threshold"
    # 缺 all：问题不含“充电桩”时被 all 排除
    all_result = evaluate_skills("设备告警", [skills[5]])
    assert all_result["matched"] == []
    assert all_result["details"][0]["reason"] == "all"

    # 超过 TopK 的候选诊断原因标记为 topk
    dup = [
        _skill(id=1, name="A", trigger="告警", prompt="p1"),
        _skill(id=2, name="B", trigger="告警", prompt="p2"),
        _skill(id=3, name="C", trigger="告警", prompt="p3"),
    ]
    topk_result = evaluate_skills("告警", dup)
    assert [m["skill"]["name"] for m in topk_result["matched"]] == ["A", "B"]
    assert any(d["reason"] == "topk" for d in topk_result["details"])

    # 兼容前端/后端返回的驼峰 minScore 字段
    strict = {"id": 1, "name": "驼峰阈值", "trigger": "告警", "prompt": "P", "minScore": 5.0}
    assert match_skills_scored("告警", [strict]) == []
