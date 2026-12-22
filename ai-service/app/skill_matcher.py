"""Skill 触发匹配器（Phase 1 规则优化 + Phase 2 增强）。

职责：
- 文本规范化（NFKC 全角转半角、小写、分隔符统一）与分词（优先 jieba，缺失时中文整词 + 二元组降级）；
- 解析 trigger 触发条件：
  * 旧格式：``设备诊断|故障排查``，``|`` 为严格 OR，支持引号精确短语；
  * 新格式（JSON 字符串）：``{"any":[...], "all":[...], "none":[...], "regex":[...]}``；
- 同义词/别名扩展：从 ``resources/skill_synonyms.json`` 加载，支持热加载与开关；
- 按「短语 / 关键词 / 正则」证据打分：关键词权重 × IDF，叠加覆盖率；
- 阈值过滤、按分数排序、TopK 截断与 Top1/Top2 冲突收敛；
- 返回可解释的命中证据 matchedBy 与逐 Skill 诊断明细，供调试接口与前端测试面板使用。

设计约束：
- 本模块只依赖 Python 标准库（jieba 为可选依赖），不导入 httpx / litellm 等运行期依赖，
  便于单独做单元测试；
- 返回原始 Skill 字典与分数，由 ``agent_runtime.match_skills`` 再补齐 toolKeys / effect /
  promptPreview 等平台展示字段，保持既有调用方兼容。

兼容性说明：
- 旧格式 trigger ``设备诊断|故障排查|告警分析``：``|`` 作为严格 OR，不再回退到二元组匹配；
- 英文/数字 token 采用 ASCII 词边界匹配，避免 ``ess`` 命中 ``address``、``12`` 命中 ``1200``；
- 中文仍使用子串包含匹配（不做词边界限制）。
"""

import hashlib
import json
import logging
import math
import os
import re
import unicodedata
from functools import lru_cache
from typing import Any, Dict, List, Optional, Tuple

logger = logging.getLogger("ai-service.skill_matcher")

# jieba 为可选依赖：安装后中文分词更准确；未安装时自动降级为「整词 + 二元组」
try:  # pragma: no cover - 取决于运行环境是否安装 jieba
    import jieba  # type: ignore

    jieba.setLogLevel(logging.ERROR)
    _JIEBA_AVAILABLE = True
except Exception:  # pragma: no cover
    jieba = None  # type: ignore
    _JIEBA_AVAILABLE = False


# ==================== 可调参数与默认权重 ====================

# 默认最低命中分数：低于该分数的 Skill 视为未命中
DEFAULT_MIN_SCORE = 1.2
# 默认最多返回的命中 Skill 数（TopK）
DEFAULT_MAX_HITS = 2
# 冲突收敛比例：Top1 分数 >= Top2 分数 * 1.5 时只保留 Top1
CONFLICT_RATIO = 1.5
# 问题文本最大参与匹配的长度，防止超长输入拖慢匹配
MAX_QUESTION_LEN = 2000
# 单条正则触发条件的最大长度，防止恶意/复杂正则拖慢匹配
MAX_REGEX_LEN = 200

# 证据权重：精确短语 > 正则 > 普通关键词 > 泛化弱词
WEIGHT_PHRASE = 3.0
WEIGHT_REGEX = 2.5
WEIGHT_KEYWORD = 1.5
WEIGHT_WEAK = 0.75
# 覆盖率加分权重：命中关键词数 / 触发关键词总数 × 0.5
COVERAGE_WEIGHT = 0.5
# IDF 下限：保证单 Skill 场景（N=1、df=1）下强关键词仍能命中
IDF_FLOOR = 0.9

# 同义词表默认路径（相对于本文件目录）
_DEFAULT_SYNONYM_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "resources", "skill_synonyms.json")

# 停用词集合：分词后按 token 精确过滤，不再做全局单字替换，避免切碎正常词语
_STOPWORDS = {
    "用户",
    "需要",
    "帮我",
    "请帮我",
    "请问",
    "一下",
    "一个",
    "怎么",
    "如何",
    "什么",
    "是否",
    "进行",
    "以及",
    "并且",
    "或者",
    "关于",
    "时候",
    "的时候",
    "当用户",
    "当我",
    "当需要",
    "可以",
    "能否",
    "有没有",
    "哪些",
    "多少",
    "怎样",
    "的",
    "了",
    "我",
    "你",
    "在",
    "对",
    "与",
    "和",
    "及",
    "或",
    "问",
    "时",
}

# 泛化弱词：单独命中权重较低（0.75），避免「分析一下」「查看数据」这类通用表达误触发 Skill；
# 多个弱词同时命中（如「数据分析」）仍可依靠累加分数通过阈值。
_WEAK_TOKENS = {
    "分析",
    "处理",
    "查询",
    "查看",
    "情况",
    "问题",
    "信息",
    "数据",
    "统计",
    "管理",
    "操作",
    "结果",
    "记录",
    "说明",
    "介绍",
}

# 分隔符正则：空白、连字符、下划线、斜杠、中英文标点统一替换为空格
_SEP_RE = re.compile(r"[\s\-_/·,，、;；:：()（）\[\]【】\"'“”]+")
# 英文/数字片段：允许中间带点（如版本号 1.5），不允许直接包含连字符（规范化后已变空格）
_ASCII_TOKEN_RE = re.compile(r"[a-z0-9]+(?:\.[a-z0-9]+)*")
# 连续中文片段
_CJK_SEG_RE = re.compile(r"[\u4e00-\u9fa5]+")
# 英文/数字 token 全匹配（用于判断是否走词边界匹配）
_ASCII_ONLY_RE = re.compile(r"^[a-z0-9]+(?:\.[a-z0-9]+)*$")
# 引号包裹的精确短语，如 "设备诊断"
_QUOTED_RE = re.compile(r'^["“](.*?)["”]$')
# 子句分隔符：兼容半角 | 与全角 ｜
_CLAUSE_SPLIT_RE = re.compile(r"[|｜]")


def _env_float(name: str, default: float) -> float:
    """读取浮点型环境变量，解析失败或缺失时回退默认值。"""
    raw = os.environ.get(name)
    if raw is None or not str(raw).strip():
        return default
    try:
        return float(raw)
    except (TypeError, ValueError):
        logger.warning("环境变量 %s=%r 无法解析为浮点数，使用默认值 %s", name, raw, default)
        return default


def _env_int(name: str, default: int) -> int:
    """读取整型环境变量，解析失败或缺失时回退默认值。"""
    raw = os.environ.get(name)
    if raw is None or not str(raw).strip():
        return default
    try:
        return int(str(raw).strip())
    except (TypeError, ValueError):
        logger.warning("环境变量 %s=%r 无法解析为整数，使用默认值 %s", name, raw, default)
        return default


def _safe_float(value: Any, default: float) -> float:
    """把 Skill 配置里的数值安全转成 float，非法值回退默认值。"""
    if value is None or value == "":
        return default
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _safe_int(value: Any, default: int) -> int:
    """把 Skill 配置里的数值安全转成 int，非法值回退默认值。"""
    if value is None or value == "":
        return default
    try:
        return int(float(value))
    except (TypeError, ValueError):
        return default


def normalize_text(text: Any) -> str:
    """文本规范化：全角转半角、小写、分隔符统一为空格并压缩空白。

    参数：
        text: 任意待规范化文本（None 视为空字符串）。

    返回：
        规范化后的文本。中文之间不额外插入空格，保留原有连续中文片段。
    """
    s = unicodedata.normalize("NFKC", str(text or "")).lower()
    s = _SEP_RE.sub(" ", s)
    return re.sub(r"\s+", " ", s).strip()


# ==================== 同义词/别名表（热加载） ====================

# 同义词缓存：path/mtime/size 变化时重新加载
_SYNONYM_CACHE: Dict[str, Any] = {"path": None, "mtime": None, "size": None, "index": {}}


def _synonyms_enabled() -> bool:
    """同义词开关：环境变量 SKILL_SYNONYMS_ENABLED 为 false/0/no/off 时关闭。"""
    raw = os.environ.get("SKILL_SYNONYMS_ENABLED", "true").strip().lower()
    return raw not in ("0", "false", "no", "off")


def _synonym_path() -> str:
    """同义词表路径：优先环境变量 SKILL_SYNONYM_PATH，否则使用默认 resources 路径。"""
    return os.environ.get("SKILL_SYNONYM_PATH") or _DEFAULT_SYNONYM_PATH


def _load_synonym_index() -> Dict[str, frozenset]:
    """加载同义词索引（term -> 同组全部词），带基于文件 mtime/size 的热加载。

    文件格式示例::

        {
          "告警": ["报警", "异常", "alarm"],
          "工单": ["维修单", "派单"]
        }

    同组内所有词双向互通（如 "报警" 也会扩展到 "告警"）。
    文件不存在、格式错误或开关关闭时返回空字典，不影响主流程。

    返回：
        Dict[规范化词, frozenset(同组规范化词)]。
    """
    if not _synonyms_enabled():
        return {}
    path = _synonym_path()
    try:
        st = os.stat(path)
    except OSError:
        return {}
    cache = _SYNONYM_CACHE
    # 文件未变化时直接复用缓存索引，避免每次请求都读文件
    if cache["path"] == path and cache["mtime"] == st.st_mtime_ns and cache["size"] == st.st_size:
        return cache["index"]

    index: Dict[str, set] = {}
    try:
        with open(path, "r", encoding="utf-8") as fp:
            data = json.load(fp)
        # 兼容两种结构：直接映射 {key: [aliases]} 或 {"synonyms": {...}}
        groups = data.get("synonyms", data) if isinstance(data, dict) else {}
        if isinstance(groups, dict):
            for key, values in groups.items():
                if isinstance(values, str):
                    values = [values]
                if not isinstance(values, list):
                    continue
                # 统一规范化并过滤空值/单字
                terms: List[str] = []
                for raw_term in [key, *values]:
                    term = normalize_text(raw_term)
                    if term and len(term) >= 2:
                        terms.append(term)
                if len(terms) < 2:
                    continue
                group = set(terms)
                for term in terms:
                    index.setdefault(term, set()).update(group)
        frozen = {k: frozenset(v) for k, v in index.items()}
    except Exception as exc:  # noqa: BLE001
        logger.warning("加载 Skill 同义词表失败 %s: %s", path, exc)
        frozen = {}

    cache.update({"path": path, "mtime": st.st_mtime_ns, "size": st.st_size, "index": frozen})
    return frozen


# ==================== 文本分词 ====================


def _cjk_segment(segment: str) -> List[str]:
    """对连续中文片段分词。

    优先使用 jieba 精确分词；未安装 jieba 时降级为：
    - 片段长度 <= 8 时保留整段；
    - 额外生成所有相邻二元组，提升短问题召回率。

    参数：
        segment: 连续中文片段（仅包含中文字符）。

    返回：
        分词结果列表（可能包含停用词与单字，由调用方统一过滤）。
    """
    if _JIEBA_AVAILABLE:
        try:
            return [w for w in jieba.lcut(segment) if w and w.strip()]
        except Exception as exc:  # pragma: no cover - 分词异常时走降级逻辑
            logger.warning("jieba 分词失败，降级为整词+二元组: %s", exc)
    words: List[str] = []
    if len(segment) <= 8:
        words.append(segment)
    for i in range(len(segment) - 1):
        words.append(segment[i : i + 2])
    return words


def tokenize(text: Any) -> List[str]:
    """把文本切分为用于匹配的 token 列表（已规范化、去停用词、去重）。

    处理逻辑：
    1. 规范化文本；
    2. 英文/数字片段：整段作为一个 token（如 ``pv``、``0088``、``1.5``）；
    3. 连续中文片段：调用 ``_cjk_segment`` 分词；
    4. 过滤长度小于 2 的 token 与停用词，并按出现顺序去重。

    参数：
        text: 原始文本（trigger 子句或用户问题）。

    返回：
        token 列表。
    """
    s = normalize_text(text)
    if not s:
        return []
    tokens: List[str] = []
    # 英文/数字片段：规范化后连字符/下划线已变为空格，因此这里得到的是分离后的整段 token
    for m in _ASCII_TOKEN_RE.finditer(s):
        tokens.append(m.group(0))
    # 中文片段：jieba 分词或整词 + 二元组降级
    for seg in _CJK_SEG_RE.findall(s):
        tokens.extend(_cjk_segment(seg))
    result: List[str] = []
    seen = set()
    for tok in tokens:
        tok = tok.strip().lower()
        if len(tok) < 2 or tok in _STOPWORDS:
            continue
        if tok not in seen:
            seen.add(tok)
            result.append(tok)
    return result


# ==================== trigger 解析 ====================


def _parse_clause(text: Any) -> Optional[Dict[str, Any]]:
    """把单个子句文本解析为子句结构。

    - 引号包裹（如 ``"设备诊断"``）：quoted=True，仅做精确短语匹配；
    - 普通文本：phrase 用于整段短语匹配，keywords 用于关键词匹配。
    """
    raw = str(text or "").strip()
    if not raw:
        return None
    m = _QUOTED_RE.match(raw)
    quoted = bool(m)
    body = (m.group(1) if m else raw).strip()
    phrase = normalize_text(body)
    keywords = [] if quoted else tokenize(body)
    if not phrase and not keywords:
        return None
    return {"raw": raw, "phrase": phrase, "quoted": quoted, "keywords": keywords}


def parse_trigger(trigger: Any) -> Dict[str, Any]:
    """解析 Skill 的 trigger 配置为触发规格（TriggerSpec）。

    支持两种格式：

    1. 旧格式（纯文本）::

           设备诊断|故障排查|"告警分析"

       ``|`` 或 ``｜`` 分隔多个子句，子句间为严格 OR；引号子句只做精确短语匹配。

    2. 新格式（JSON 字符串）::

           {"any":["设备诊断","故障排查"], "all":["储能"], "none":["预测"], "regex":["告警编号\\s*\\d+"]}

       - any：任一子句命中即产生证据（参与打分）；
       - all：全部子句必须命中，否则该 Skill 被排除；
       - none：任一子句命中即排除该 Skill；
       - regex：正则命中产生 2.5 分证据（忽略大小写，长度上限 200）。

    参数：
        trigger: Skill 触发条件原始字符串。

    返回：
        TriggerSpec 字典：``{"any": [子句], "all": [子句], "none": [子句], "regex": [模式字符串]}``。
    """
    spec: Dict[str, Any] = {"any": [], "all": [], "none": [], "regex": []}
    raw = str(trigger or "").strip()
    if not raw:
        return spec

    # JSON 格式：解析失败时记录告警并回退旧格式文本解析
    if raw.startswith("{"):
        try:
            obj = json.loads(raw)
        except Exception as exc:  # noqa: BLE001
            logger.warning("trigger 为非法 JSON，回退文本解析: %s", exc)
            obj = None
        if isinstance(obj, dict):
            for key in ("any", "all", "none"):
                values = obj.get(key)
                if isinstance(values, str):
                    values = [values]
                if not isinstance(values, list):
                    continue
                for value in values:
                    clause = _parse_clause(value)
                    if clause:
                        spec[key].append(clause)
            regex_values = obj.get("regex")
            if isinstance(regex_values, str):
                regex_values = [regex_values]
            if isinstance(regex_values, list):
                for value in regex_values:
                    pattern = str(value or "").strip()
                    # 兼容 /pattern/ 写法，去掉首尾斜杠
                    if len(pattern) >= 2 and pattern.startswith("/") and pattern.endswith("/"):
                        pattern = pattern[1:-1]
                    if not pattern:
                        continue
                    if len(pattern) > MAX_REGEX_LEN:
                        logger.warning("忽略超长正则触发条件（长度 %s > %s）", len(pattern), MAX_REGEX_LEN)
                        continue
                    spec["regex"].append(pattern)
            return spec

    # 旧格式：按 | 拆分为严格 OR 子句
    for part in _CLAUSE_SPLIT_RE.split(raw):
        clause = _parse_clause(part)
        if clause:
            spec["any"].append(clause)
    return spec


@lru_cache(maxsize=256)
def _compile_regex(pattern: str) -> Optional[re.Pattern]:
    """编译正则并缓存；非法正则记录告警后返回 None（跳过该条，不影响其他触发条件）。"""
    try:
        return re.compile(pattern, re.IGNORECASE)
    except re.error as exc:
        logger.warning("无效的正则触发条件 %r: %s", pattern, exc)
        return None


# ==================== 匹配与打分 ====================


def _is_weak_phrase(phrase: str) -> bool:
    """判断短语是否完全由泛化弱词组成。

    例如 ``分析``、``查看数据``：若整段短语只是通用表达，则不给予精确短语高分（3.0），
    而是按关键词权重（0.75）参与打分，避免“分析一下”误触发含“分析”子句的 Skill。
    """
    if not phrase:
        return True
    if phrase in _WEAK_TOKENS:
        return True
    toks = tokenize(phrase)
    return bool(toks) and all(t in _WEAK_TOKENS for t in toks)


def _phrase_in_question(phrase: str, q_norm: str) -> bool:
    """判断规范化短语是否出现在规范化问题中。

    纯英文/数字/空格组成的短语使用 ASCII 词边界匹配，避免 ``ess`` 命中 ``address``；
    含中文的短语直接做子串匹配。
    """
    if not phrase or len(phrase) < 2:
        return False
    if re.fullmatch(r"[a-z0-9 .]+", phrase):
        pattern = rf"(?<![a-z0-9]){re.escape(phrase)}(?![a-z0-9])"
        return re.search(pattern, q_norm) is not None
    return phrase in q_norm


def _find_span(term: str, q_norm: str) -> Optional[Tuple[int, int]]:
    """在规范化问题中查找 token 首次出现的位置区间。

    英文/数字 token 使用 ASCII 词边界（前后不能是字母/数字）；
    中文 token 直接子串查找。

    参数：
        term: 关键词 token（已小写）。
        q_norm: 规范化后的问题文本。

    返回：
        命中时返回 (start, end)，未命中返回 None。
    """
    if _ASCII_ONLY_RE.fullmatch(term):
        m = re.search(rf"(?<![a-z0-9]){re.escape(term)}(?![a-z0-9])", q_norm)
        return m.span() if m else None
    idx = q_norm.find(term)
    if idx < 0:
        return None
    return idx, idx + len(term)


def _find_token_match(
    tok: str,
    q_norm: str,
    syn_index: Dict[str, frozenset],
) -> Optional[Tuple[int, int, Optional[str]]]:
    """在问题中查找关键词（含同义词/别名）的命中位置。

    优先尝试原词与同组别名：命中多个时取匹配长度最长者（其次位置靠前者），
    返回 ``(start, end, via)``，其中 via 为实际命中的别名（原词命中时为 None）。

    参数：
        tok: 规范化后的触发关键词。
        q_norm: 规范化后的问题文本。
        syn_index: 同义词索引（term -> 同组全部词）。

    返回：
        命中返回 (start, end, via)；未命中返回 None。
    """
    aliases = syn_index.get(tok)
    if aliases:
        # 原词优先，别名按长度降序（长别名更具体，优先采用）
        variants = [tok] + sorted((a for a in aliases if a != tok), key=lambda x: (-len(x), x))
    else:
        variants = [tok]
    best: Optional[Tuple[int, int, Optional[str]]] = None
    for variant in variants:
        span = _find_span(variant, q_norm)
        if span is None:
            continue
        start, end = span
        via = None if variant == tok else variant
        if best is None:
            best = (start, end, via)
        else:
            best_len = best[1] - best[0]
            cur_len = end - start
            # 更长的命中优先；长度相同时位置靠前的优先
            if cur_len > best_len or (cur_len == best_len and start < best[0]):
                best = (start, end, via)
    return best


def _clause_hit(clause: Dict[str, Any], q_norm: str, syn_index: Dict[str, frozenset]) -> bool:
    """判断单个子句是否命中问题（用于 all / none 校验）。

    命中条件：非弱词短语整段出现，或任一关键词（含同义词）命中。
    """
    phrase = clause["phrase"]
    if phrase and (clause["quoted"] or not _is_weak_phrase(phrase)) and _phrase_in_question(phrase, q_norm):
        return True
    for tok in clause["keywords"]:
        if _find_token_match(tok, q_norm, syn_index):
            return True
    return False


def _compile_skills(
    skills: List[Dict[str, Any]],
) -> Tuple[List[Dict[str, Any]], Dict[str, int], Dict[str, frozenset]]:
    """预编译 Skill 列表并统计关键词文档频率 df。

    编译所有 Skill（包括禁用的，便于测试面板给出“已禁用”诊断），但 df 只统计启用的 Skill；
    对每个启用 Skill 的 any + all 子句关键词统计 df（每个 Skill 对同一 token 只计一次），
    none 子句不参与 df 与覆盖率分母。

    参数：
        skills: Skill 配置列表。

    返回：
        (compiled, df, syn_index)：
        - compiled：每项包含 skill、trigger、spec（TriggerSpec）、terms（去重关键词）、enabled；
        - df：token -> 包含该 token 的启用 Skill 数量；
        - syn_index：同义词索引。
    """
    compiled: List[Dict[str, Any]] = []
    df: Dict[str, int] = {}
    syn_index = _load_synonym_index()
    for skill in skills or []:
        if not isinstance(skill, dict):
            continue
        # 字段缺省视为启用，与旧逻辑保持一致
        enabled = not (skill.get("enabled") is False or skill.get("on") is False)
        # 兼容 trigger / triggerCond / trigger_cond 三种字段命名
        trigger = str(skill.get("trigger") or skill.get("triggerCond") or skill.get("trigger_cond") or "")
        spec = parse_trigger(trigger)
        terms: List[str] = []
        if enabled:
            # 正例子句：有 any/regex 时 all 只作为门槛条件，不单独贡献分数与覆盖率；
            # 仅配置 all（没有 any 和 regex）时，all 子句同时作为正例证据。
            positive_clauses = spec["any"] if (spec["any"] or spec["regex"]) else spec["all"]
            seen = set()
            for clause in positive_clauses:
                for tok in clause["keywords"]:
                    if tok not in seen:
                        seen.add(tok)
                        terms.append(tok)
            for tok in seen:
                df[tok] = df.get(tok, 0) + 1
        compiled.append(
            {
                "skill": skill,
                "trigger": trigger,
                "spec": spec,
                "terms": terms,
                "enabled": enabled,
            }
        )
    return compiled, df, syn_index


def _score_compiled(
    item: Dict[str, Any],
    q_norm: str,
    q_regex: str,
    df: Dict[str, int],
    n_skills: int,
    syn_index: Dict[str, frozenset],
) -> Tuple[float, List[Dict[str, Any]], Optional[str]]:
    """计算单个 Skill 的匹配分数、命中证据与排除原因。

    处理顺序：
    1. none 子句：任一命中直接排除（excluded="none"）；
    2. all 子句：任一未命中直接排除（excluded="all"）；
    3. 正例子句（有 any 或 regex 时取 any；仅配置 all 时取 all）：
       - 短语命中（非弱词或引号短语）计 3.0 分，并跳过该子句关键词，避免重复计分；
       - 未短语命中的子句拆关键词，命中后按「权重 × IDF」计分；
         关键词匹配区间按最长优先去重，避免「设备告警」与「设备」「告警」重复累加；
    4. 正则：命中计 2.5 分；
    5. 覆盖率加分 = 0.5 × 命中关键词数 / 触发关键词总数；
    6. 无任何证据时 excluded="no_evidence"。

    参数：
        item: _compile_skills 产出的单条编译结果。
        q_norm: 规范化后的问题文本（分隔符已统一为空格，用于短语/关键词匹配）。
        q_regex: 保留标点的轻量规范化问题文本（NFKC + 小写，用于正则匹配）。
        df: 关键词文档频率映射。
        n_skills: 启用 Skill 总数。
        syn_index: 同义词索引。

    返回：
        (score, matchedBy, excluded)：
        - matchedBy：命中证据列表（type=phrase/keyword/regex）；
        - excluded：None 表示正常通过校验；"none"/"all"/"no_evidence" 表示被排除。
    """
    spec = item["spec"]

    # 1. none 排除：任一否定条件命中即排除
    for clause in spec["none"]:
        if _clause_hit(clause, q_norm, syn_index):
            return 0.0, [], "none"

    # 2. all 必选：任一条件未命中即排除
    for clause in spec["all"]:
        if not _clause_hit(clause, q_norm, syn_index):
            return 0.0, [], "all"

    reasons: List[Dict[str, Any]] = []
    score = 0.0

    # 3. 收集正例子句的短语 / 关键词证据：
    #    有 any 或 regex 时，all 只作为门槛条件不贡献分数；仅配置 all 时 all 作为正例证据
    positive_clauses = spec["any"] if (spec["any"] or spec["regex"]) else spec["all"]
    matched_spans: List[Tuple[int, int, str, Optional[str]]] = []
    for clause in positive_clauses:
        phrase = clause["phrase"]
        # 仅当短语不是纯泛化弱词时才按精确短语计 3.0 分；
        # 纯弱词短语（如“分析”“查看数据”）继续走下面的关键词打分逻辑；
        # 引号短语由用户显式指定精确匹配，不受弱词限制
        if (
            phrase
            and (clause["quoted"] or not _is_weak_phrase(phrase))
            and _phrase_in_question(phrase, q_norm)
        ):
            score += WEIGHT_PHRASE
            reasons.append({"type": "phrase", "term": phrase, "weight": WEIGHT_PHRASE})
            continue
        for tok in clause["keywords"]:
            hit = _find_token_match(tok, q_norm, syn_index)
            if hit:
                start, end, via = hit
                matched_spans.append((start, end, tok, via))

    # 4. 正则证据：命中一条计 2.5 分（非法正则在编译阶段已跳过）
    #    正则匹配保留标点的轻量规范化文本（仅 NFKC + 小写），避免连字符/冒号被替换为空格后无法匹配
    for pattern in spec["regex"]:
        compiled = _compile_regex(pattern)
        if compiled and compiled.search(q_regex):
            score += WEIGHT_REGEX
            reasons.append({"type": "regex", "term": pattern, "weight": WEIGHT_REGEX})

    # 重叠关键词最长优先去重：先按长度降序，再按起始位置升序，最后按词面字典序保证稳定
    matched_spans.sort(key=lambda x: (-(x[1] - x[0]), x[0], x[2]))
    kept_spans: List[Tuple[int, int]] = []
    kept_terms: List[Tuple[str, Optional[str]]] = []
    for start, end, tok, via in matched_spans:
        # 与已保留区间有交集则跳过（半开区间重叠判断）
        if any(not (end <= s or start >= e) for s, e in kept_spans):
            continue
        kept_spans.append((start, end))
        kept_terms.append((tok, via))

    # 关键词证据计分：权重 × IDF（同一 canonical token 只计一次）
    counted_terms = set()
    matched_count = 0
    for tok, via in kept_terms:
        if tok in counted_terms:
            continue
        counted_terms.add(tok)
        matched_count += 1
        idf = max(IDF_FLOOR, math.log(1 + n_skills / (1 + df.get(tok, 1))))
        weight = WEIGHT_WEAK if tok in _WEAK_TOKENS else WEIGHT_KEYWORD
        score += weight * idf
        reason: Dict[str, Any] = {
            "type": "keyword",
            "term": tok,
            "weight": weight,
            "idf": round(idf, 3),
        }
        # 通过同义词/别名命中时记录实际命中的词，便于调试排查
        if via:
            reason["via"] = via
        reasons.append(reason)

    # 5. 覆盖率加分：命中关键词数 / 触发关键词总数
    total_terms = item["terms"]
    if total_terms and matched_count:
        score += COVERAGE_WEIGHT * (matched_count / len(total_terms))

    # 6. 没有任何正例证据视为未命中
    if not reasons:
        return 0.0, [], "no_evidence"
    return score, reasons, None


def _id_sort_key(value: Any) -> Tuple[int, Any]:
    """生成稳定的 id 排序键：数字 id 按数值排在前，其他按字符串排在后。"""
    if isinstance(value, int):
        return 0, value
    text = str(value or "")
    if text.isdigit():
        return 0, int(text)
    return 1, text


def _dedupe(results: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """按 Skill 名称与 prompt 哈希去重，保留分数更高（已排序靠前）的一项。"""
    seen_names = set()
    seen_prompts = set()
    unique: List[Dict[str, Any]] = []
    for item in results:
        skill = item["skill"]
        name = str(skill.get("name") or "").strip()
        prompt = str(skill.get("prompt") or "")
        prompt_hash = hashlib.sha1(prompt.encode("utf-8")).hexdigest() if prompt else ""
        if (name and name in seen_names) or (prompt_hash and prompt_hash in seen_prompts):
            continue
        if name:
            seen_names.add(name)
        if prompt_hash:
            seen_prompts.add(prompt_hash)
        unique.append(item)
    return unique


def evaluate_skills(
    question: str,
    skills: List[Dict[str, Any]],
    *,
    max_hits: Optional[int] = None,
    min_score: Optional[float] = None,
) -> Dict[str, Any]:
    """评估所有 Skill 的匹配情况，返回命中列表与逐 Skill 诊断明细。

    处理流程：
    1. 空问题/空 Skill 直接返回空结果；超长问题截断到 MAX_QUESTION_LEN；
    2. 预编译全部 Skill（含禁用项），统计启用 Skill 的关键词 df；
    3. 逐个 Skill 校验 none/all → 打分 → 阈值判断，记录诊断明细；
    4. 命中候选按分数降序 → priority 降序 → id 升序排序；
    5. 同名/同 prompt 去重；
    6. 按 max_hits 截断（参数 > 环境变量 SKILL_MATCH_TOP_K > 2；<=0 表示不限制）；
    7. 冲突收敛：Top1 分数 >= Top2 × 1.5 时只保留 Top1；
    8. 写入 rank（从 1 开始）。

    参数：
        question: 用户问题。
        skills: Skills 配置列表，每项支持字段：
            id、name、trigger/triggerCond/trigger_cond、prompt、tools、enabled/on、
            priority（可选，排序平局时使用）、min_score/minScore（可选，Skill 级阈值）。
        max_hits: 最大返回数量，None 时读取环境变量 SKILL_MATCH_TOP_K（默认 2）。
        min_score: 全局最低分数覆盖，None 时优先取 Skill.min_score，再取环境变量
            SKILL_MATCH_THRESHOLD（默认 1.2）。

    返回：
        ``{"matched": [...], "details": [...]}``：
        - matched：最终命中列表，每项包含 skill、score、matchedBy、priority、rank；
        - details：每个 Skill 的诊断明细（按分数降序），包含 skill、score、threshold、
          matched、reason（空字符串表示命中；disabled/none/all/no_evidence/threshold/topk）、
          matchedBy、priority、rank（仅命中项有）。
    """
    result: Dict[str, Any] = {"matched": [], "details": []}
    q = str(question or "").strip()
    if not q or not skills:
        return result
    if len(q) > MAX_QUESTION_LEN:
        q = q[:MAX_QUESTION_LEN]
    q_norm = normalize_text(q)
    if not q_norm:
        return result
    # 正则匹配使用的轻量规范化文本：只做 NFKC 与小写，保留连字符、冒号等标点
    q_regex = unicodedata.normalize("NFKC", q).lower()

    compiled, df, syn_index = _compile_skills(skills)
    if not compiled:
        return result
    # IDF 只按启用 Skill 数量计算，禁用项不参与
    enabled_count = sum(1 for item in compiled if item["enabled"])
    n_skills = max(enabled_count, 1)

    # 阈值与 TopK 解析顺序：函数参数 > 环境变量 > 内置默认值
    default_min = _env_float("SKILL_MATCH_THRESHOLD", DEFAULT_MIN_SCORE)
    limit = _env_int("SKILL_MATCH_TOP_K", DEFAULT_MAX_HITS) if max_hits is None else max_hits

    candidates: List[Dict[str, Any]] = []
    details: List[Dict[str, Any]] = []
    for item in compiled:
        skill = item["skill"]
        # Skill 级阈值：函数参数优先，其次 Skill.min_score / minScore，最后全局默认值
        threshold = min_score if min_score is not None else _safe_float(
            skill.get("min_score", skill.get("minScore")), default_min
        )
        priority = _safe_int(skill.get("priority"), 0)
        detail: Dict[str, Any] = {
            "skill": skill,
            "score": 0.0,
            "threshold": round(threshold, 3),
            "matched": False,
            "reason": "",
            "matchedBy": [],
            "priority": priority,
        }
        # 禁用项直接标记诊断原因，不参与匹配
        if not item["enabled"]:
            detail["reason"] = "disabled"
            details.append(detail)
            continue
        score, reasons, excluded = _score_compiled(item, q_norm, q_regex, df, n_skills, syn_index)
        detail["score"] = round(score, 3)
        detail["matchedBy"] = reasons
        if excluded is not None:
            # none/all/no_evidence 三类排除原因
            detail["reason"] = excluded
            details.append(detail)
            continue
        if score < threshold:
            # 有证据但分数未达到阈值
            detail["reason"] = "threshold"
            details.append(detail)
            continue
        detail["matched"] = True
        details.append(detail)
        candidates.append(
            {
                "skill": skill,
                "score": round(score, 3),
                "matchedBy": reasons,
                "priority": priority,
                "detail": detail,
            }
        )

    if candidates:
        # 排序：分数高优先，其次 priority 高优先，最后 id 小优先
        candidates.sort(key=lambda r: (-r["score"], -r["priority"], _id_sort_key(r["skill"].get("id"))))
        candidates = _dedupe(candidates)

        # TopK 截断：limit <= 0 表示不限制数量
        if limit is not None and limit > 0:
            candidates = candidates[:limit]

        # 冲突收敛：Top1 显著领先 Top2 时只保留 Top1，避免注入冲突提示词
        if len(candidates) >= 2 and candidates[0]["score"] >= CONFLICT_RATIO * candidates[1]["score"]:
            candidates = candidates[:1]

        # 写入最终排名，并回写诊断明细的 rank
        for idx, cand in enumerate(candidates, 1):
            cand["rank"] = idx
            cand["detail"]["rank"] = idx

        # 通过校验但未进入最终 TopK 的候选，诊断原因标记为 topk
        final_ids = {id(c["detail"]) for c in candidates}
        for detail in details:
            if detail["matched"] and id(detail) not in final_ids:
                detail["matched"] = False
                detail["reason"] = "topk"

    # 明细排序：命中项优先、分数降序、priority 降序、id 升序
    details.sort(
        key=lambda d: (
            not d["matched"],
            -d["score"],
            -d["priority"],
            _id_sort_key(d["skill"].get("id")),
        )
    )
    result["matched"] = [
        {
            "skill": c["skill"],
            "score": c["score"],
            "matchedBy": c["matchedBy"],
            "priority": c["priority"],
            "rank": c["rank"],
        }
        for c in candidates
    ]
    result["details"] = details
    return result


def match_skills_scored(
    question: str,
    skills: List[Dict[str, Any]],
    *,
    max_hits: Optional[int] = None,
    min_score: Optional[float] = None,
) -> List[Dict[str, Any]]:
    """根据用户问题匹配 Skill 并返回带分数、排名与命中证据的结果。

    参数与返回值同 ``evaluate_skills`` 的 matched 部分；详细说明见 ``evaluate_skills``。
    """
    return evaluate_skills(question, skills, max_hits=max_hits, min_score=min_score)["matched"]
