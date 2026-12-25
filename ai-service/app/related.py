"""在一次授权的图谱快照中解析问数范围。所有答案依据、计数均来自实际实例。"""

import re
import unicodedata
from collections import Counter
from dataclasses import dataclass, field

from .errors import AIError, ERR_WORKFLOW_FAILED

PROJECT, SITE, DEVICE = "Project", "Site", "Device"
NAMES = {PROJECT: "项目", SITE: "站点", DEVICE: "设备"}
# 同一个业务词可以描述站点业务，也可以描述具体设备类型，两者不能互推。
DEVICE_NAMES = {"备电设备": "BackupPower", "油机": "DieselGen", "储能柜": "StorageCabinet",
                "充电桩": "ChargePile", "换电柜": "SwapCabinet", "光伏站点": "PvStation"}
DEVICE_LABELS = {code: label for label, code in DEVICE_NAMES.items()}
CODE = re.compile(r"(?<![a-z0-9])[a-z]{1,16}[-_]?\d[\w-]*", re.ASCII)
ANAPHORA = re.compile(r"其中|它们?|这些|这个|这[个些台座]|该|上述|刚才|前面|那个|那些|里面|这里|该站|该点")
SINGLE = re.compile(r"这个|这台|这座|那个|该|它(?!们)")
SITE_WORD = re.compile(r"站点|点位|场站|备电站|备电点|哪个站|哪些站|几座站|该站|所在站|电站")
BACKUP_SITE = re.compile(r"备电(?:业务|类|的)?(?:站|点|项目)|(?:站点|点位).*?(?:做|是|属于|开展|有)备电(?:业务|$)|备电业务")
STATUS = re.compile("在线|离线|状态|在网|运行情况|运营情况")
UNAVAILABLE = re.compile("续航|时长|多久|电量|收入|收益|费用|故障|工单|告警|温度|电压|电流|电价|报警|剩余|时数|电池容量|多少钱|预测|曲线")


def norm(value):
    return re.sub(r"\s+", "", unicodedata.normalize("NFKC", str(value or "")).lower())


@dataclass
class Instance:
    id: str
    type: str
    label: str
    props: dict
    code: str
    name: str

    @property
    def kind(self):
        return self.type if self.type in (PROJECT, SITE) else DEVICE

    def title(self):
        return self.label if self.code in self.label else f"{self.label}（{self.code}）"

    def state(self):
        if self.kind != DEVICE:
            return self.props.get("status", "")
        online = str(self.props.get("online", "")).lower()
        return {"true": "在线", "false": "离线", "1": "在线", "0": "离线"}.get(online, "在线状态未知")

    def details(self):
        if self.kind == DEVICE:
            parts = [self.name, self.state()]
            if self.props.get("powerKw") is not None:
                parts.append(f"{self.props['powerKw']} kW")
        elif self.kind == PROJECT:
            parts = [f"项目状态为{self.state()}"] if self.state() else []
        else:
            parts = [self.props.get(k) for k in ("businessType", "area", "status")]
        summary = "，".join(str(s) for s in parts if s)
        return self.title() + (" · " + summary if summary else "")


@dataclass
class Selection:
    ids: list = field(default_factory=list)
    answer: str = ""
    evidence: list = field(default_factory=list)
    status: str = "ok"
    via_sites: list = field(default_factory=list)
    device_counts: dict = field(default_factory=dict)
    direct_answer: str = ""


def notice(message, status="clarify"):
    return Selection(answer=message, status=status)


class QuestionGraph:
    """只沿着项目、站点、设备三个层级单向前进或反查，不把相邻项目混入结果。"""

    def __init__(self, snapshot, limit):
        self.limit = max(1, min(int(limit), 50))
        if not isinstance(snapshot, dict) or not all(isinstance(snapshot.get(k), list) for k in ("nodes", "edges")):
            raise AIError(ERR_WORKFLOW_FAILED, "本体查询没有返回有效的图谱数据，请重试。")
        self.nodes = {}
        self.links = {}
        for row in snapshot["nodes"]:
            props = row.get("props") or {}
            code = str(props.get("code") or row.get("localId") or row["id"].split(":")[-1])
            name = row.get("typeName") or DEVICE_LABELS.get(row["type"], "设备")
            node = Instance(row["id"], row["type"], row.get("label") or code, props, code, name)
            self.nodes[node.id] = node
            self.links[node.id] = set()
        for edge in snapshot["edges"]:
            a, b = edge["source"], edge["target"]
            step = {"organize": (PROJECT, SITE), "mount": (SITE, DEVICE)}.get(edge["relationKey"])
            if a in self.nodes and b in self.nodes and (self.nodes[a].kind, self.nodes[b].kind) == step:
                self.links[a].add(b)
                self.links[b].add(a)

    def walk(self, seeds, target):
        """返回以目标实例去重的实际路径。同层查询只筛选已有范围。"""
        paths = {}
        for key in seeds:
            kind = self.nodes[key].kind
            if kind == target:
                paths[key] = [key]
            elif SITE in (kind, target):
                for end in self.links[key]:
                    if self.nodes[end].kind == target:
                        paths[end] = [key, end]
            else:
                for mid in self.links[key]:
                    for end in self.links[mid]:
                        if self.nodes[end].kind == target:
                            paths[end] = [key, mid, end]
        return paths

    def locate(self, text):
        """优先编码，名称以最长匹配为准。返回移除对象名称后的问句以免误判对象类型。"""
        tokens = set(CODE.findall(text))
        if tokens:
            found = [n for n in self.nodes.values() if norm(n.code) in tokens]
            if tokens - {norm(n.code) for n in found}:
                return [], text, notice("在当前查询范围内未找到该编号，请核对编号或本体范围。", "empty")
            if len(found) != len(tokens):
                return [], text, notice("编号对应多个对象，请补充对象名称或所属站点。")
        else:
            found = [n for n in self.nodes.values() if norm(n.label) in text and norm(n.label)]
            found = [n for n in found if not any(norm(n.label) != norm(m.label)
                     and norm(n.label) in norm(m.label) for m in found)]
            if len({norm(n.label) for n in found}) < len(found):
                return [], text, notice("有多个同名对象，请补充编号：" + "、".join(n.code for n in found[:6]))
        for n in found:
            text = text.replace(norm(n.label), "").replace(norm(n.code), "")
        return [n.id for n in found], text, None

    def ask(self, question, previous):
        text = norm(question)
        if not text or UNAVAILABLE.search(text):
            return notice("本体中没有可核实的该项数据。可查询项目、站点、设备归属和图谱记录状态。", "unsupported")
        anchors, rest, error = self.locate(text)
        if error:
            return error
        # “这个站点”是查询起点，而“这个站点有哪些设备”中的设备是目标。
        pronoun = re.search(r"(?:这个|该|这座|这些|那个|那些|这台)(站点|站|点位|项目|设备)", rest)
        ref = {"站点": SITE, "站": SITE, "点位": SITE, "项目": PROJECT, "设备": DEVICE}
        if pronoun:
            rest = rest.replace(pronoun.group(), "")
        subtype = next((value for word, value in DEVICE_NAMES.items() if word in rest), None)
        backup_site = bool(BACKUP_SITE.search(rest))
        asks_device = bool(subtype or re.search("设备|机组|装置|终端|挂载了什么", rest))
        asks_site = bool(SITE_WORD.search(rest)) and subtype != "PvStation"
        asks_project = "项目" in rest
        # “哪些站点有备电设备”从设备反查站点，“备电站点有哪些设备”从站点正查全部设备。
        reverse = re.search(r"(?:哪些|哪个|多少个|多少座|几座|几个|哪几个)(?:备电)?(项目|站点|点位|站)", rest)
        indirect = re.search(r"^(?:那|还)?(?:归属|属于|在哪|是哪个|所在|挂载|下属|有几台|有多少台)", rest)
        if not anchors and (pronoun or ANAPHORA.search(text) or (previous.ids and (indirect or
                (not any((asks_site, asks_project, asks_device)) and STATUS.search(text))))):
            anchors = previous.ids
            if pronoun and ref[pronoun[1]] == SITE and previous.via_sites:
                # 设备反查项目后，“这个站点”指路径上的站点，不能展开该项目下的其他站点。
                anchors = previous.via_sites
            elif pronoun:
                anchors = list(self.walk(anchors, ref[pronoun[1]]))
            if not anchors:
                return notice("请先指定项目、站点或设备的名称或编号，再继续追问。")
            if SINGLE.search(text) and len(anchors) > 1:
                return notice("当前有多个候选，请指定其中一个：" + "、".join(
                    self.nodes[k].title() for k in anchors[:5]))
        kinds = {self.nodes[k].kind for k in anchors}
        if not anchors:
            # 带有未识别限定名称时不得退化成整个租户的清单。
            area = next((n.props.get("area") for n in self.nodes.values() if n.kind == SITE
                         and n.props.get("area") and norm(n.props["area"]) in rest), None)
            if area:
                anchors = [k for k, n in self.nodes.items() if n.kind == SITE and n.props.get("area") == area]
            elif re.search(r"不存在|未找到|未知|没[有查]+这个", rest):
                return notice("未能定位对象，请提供准确名称或编号，例如 BP-01。", "empty")
            else:
                # 保留常见的全局问法；不能把一个图谱中没有的项目当作“所有项目”。
                residue = re.sub(r"请问|请|帮我|查一下|查询|查看|列出|统计|显示|给我|平台|图谱|当前|现在|中|"
                                 r"目前|系统|一览|为我|介绍|一下|多少个|多少台|多少座|具备|包括|包含|挂载|关联|分别|告诉我|"
                                 r"哪个|哪座|隶属于|归属|所在|在|属于|下属|部署|安装|做了|开展|涉及|配置|拥有|配备|负责|"
                                 r"有哪些|哪些|哪几个|多少|几台|几个|几座|所有|全部|共有|一共|总共|总数|数量|清单|列表|"
                                 r"备电|业务|项目|站点|点位|场站|设备|油机|光伏|充电桩|储能柜|换电柜|在线|离线|状态|"
                                 r"运行|的|和|下|有|做|是|属于|类型|分布|情况|个|台|座|吗|呢|了|[?？。!！,，、:：]", "", rest)
                if residue:
                    return notice("没有识别出查询范围，请提供图谱中的对象名称或编号。", "empty")
        if not anchors and not (asks_device or asks_site or asks_project or backup_site):
            return notice("请说明要查的项目、站点或设备，例如“智慧能源一期有哪些站点？”")
        if DEVICE in kinds and re.search("在哪|哪里|位置|哪儿", rest):
            asks_site = True
        if DEVICE in kinds and asks_project:
            target = PROJECT
        elif reverse:
            target = ref[reverse[1]]
        elif asks_project and (SITE in kinds or not asks_device and not asks_site):
            target = PROJECT
        elif asks_site and (DEVICE in kinds or not asks_device):
            target = SITE
        elif asks_device:
            target = DEVICE
        elif backup_site:
            target = SITE
        elif len(kinds) == 1:
            target = next(iter(kinds))
        else:
            return notice("请说明要查的是项目、站点还是设备。")
        if not anchors:
            start = SITE if backup_site else target
            anchors = [k for k, n in self.nodes.items() if n.kind == start]
        scope = "、".join(self.nodes[k].title() for k in anchors[:4]) if kinds else ""
        source_device = self.nodes[anchors[0]] if kinds == {DEVICE} and len(anchors) == 1 else None
        if backup_site:
            sites = self.walk(anchors, SITE)
            anchors = [k for k in sites if self.nodes[k].props.get("businessType") == "备电"]
            if target == SITE:
                paths = {k: sites[k] for k in anchors}
            else:
                paths = self.walk(anchors, target)
        else:
            paths = self.walk(anchors, target)
        if subtype and target == DEVICE:
            paths = {k: path for k, path in paths.items() if self.nodes[k].type == subtype}
        elif subtype and target in (SITE, PROJECT) and DEVICE not in kinds:
            # 目标是归属方时，须有真实的下挂设备作为查询依据。
            matching = self.walk([k for k, n in self.nodes.items() if n.type == subtype], target)
            paths = {k: matching[k] for k in paths if k in matching}
        # 单问“在线吗”应返回真实状态，问“有几台在线”才按状态筛选。
        state_filter = re.search(r"在线|离线", rest)
        unknown = 0
        if (paths and state_filter and not ("在线" in rest and "离线" in rest) and
                re.search("多少|几台|几个|几座|数量|哪些|在线的|离线的|(?:在线|离线)(?:设备|站点)", rest)):
            wanted = state_filter[0]
            unknown = sum(self.nodes[k].state() not in ("在线", "离线") for k in paths)
            paths = {k: path for k, path in paths.items() if self.nodes[k].state() == wanted}
            if not paths:
                unknown_hint = f"另有 {unknown} 条状态未知。" if unknown else ""
                return notice(f"图谱中明确记录为{wanted}的{NAMES[target]}共 0 条。{unknown_hint}", "empty")
        if backup_site and (target == DEVICE or (target == PROJECT and kinds == {DEVICE})):
            paths = {k: sites[path[0]][:-1] + path for k, path in paths.items()}
        title = "备电站点" if backup_site and target == SITE else NAMES[target]
        if subtype and target == DEVICE:
            title = DEVICE_LABELS[subtype]
        if not paths:
            extra = "（属于备电业务站点）" if kinds == {SITE} and backup_site and anchors else ""
            return notice(f"{scope}{extra}在当前图谱中未查到对应的{title}记录或关联，请核对本体范围和关系。", "empty")
        ids = sorted(paths, key=lambda k: self.nodes[k].code)
        evidence = []
        for key in ids[:self.limit]:
            path = paths[key]
            parts = [self.nodes[k].title() for k in path[:-1]] + [self.nodes[key].details()]
            evidence.append(" → ".join(parts))
        suffix = f"（仅列前 {self.limit} 条）" if len(ids) > self.limit else ""
        via_sites = []
        if target == PROJECT and kinds in ({DEVICE}, {SITE}):
            via_sites = sorted(k for k in self.walk(anchors, SITE)
                               if self.links[k].intersection(paths))
        device_counts = {}
        if target == DEVICE:
            # 按全量匹配计算，不能把站点业务类型当作设备类型，或仅统计展示的前几条。
            device_counts = dict(Counter(self.nodes[k].name for k in ids))
            if len(device_counts) > 1:
                suffix += "，其中" + "、".join(f"{name} {count} 台" for name, count in device_counts.items())
        if unknown:
            suffix += f"。另有 {unknown} 条状态未知"
        if target == DEVICE and (STATUS.search(text) or len(device_counts) > 1):
            suffix += "。图谱未提供实时采集时间，不能确认当前实时状态"
        unit = "台" if target == DEVICE else "条"
        summary = f"{title}共 {len(ids)} {unit}{suffix}。"
        direct = ""
        if len(device_counts) > 1:
            lines = [self.nodes[k].details() for k in ids[:self.limit]]
            location = f"{scope}的" if kinds == {SITE} and len(anchors) == 1 else ""
            direct = location + summary + "\n\n" + "\n".join(f"- {line}" for line in lines)
        elif target == PROJECT and source_device and len(via_sites) == 1:
            # 跨两级反查时明确每个属性的归属，避免把项目状态误读为站点或设备状态。
            lines = []
            for key in ids[:self.limit]:
                site, project = self.nodes[via_sites[0]], self.nodes[key]
                line = f"{source_device.title()} 挂载在{site.title()}，该站点属于{project.title()}。"
                if project.state():
                    line += f"图谱记录的项目状态为{project.state()}。"
                lines.append(line)
            direct = lines[0] if len(ids) == 1 else summary + "\n\n" + "\n".join(lines)
        return Selection(ids, summary, evidence, via_sites=via_sites, device_counts=device_counts,
                         direct_answer=direct)

    def query(self, question, history):
        previous = Selection()
        # 旧记录可重放提问。新记录携带节点给出的编码，按当前授权重新解析；
        # 不采信历史回答里的数量或状态，也不让无权访问的对象扩大查询范围。
        for turn in (history[-6:] if isinstance(history, list) else []):
            if not isinstance(turn, dict):
                continue
            if turn.get("role") == "user" and isinstance(turn.get("content"), str):
                previous = self.ask(turn["content"][:800], previous)
            codes = turn.get("ontologyCodes")
            if turn.get("role") == "assistant" and isinstance(codes, list) and len(codes) <= 50:
                wanted = {code for code in codes if isinstance(code, str)}
                ids = [k for k, n in self.nodes.items() if n.code in wanted]
                # 只沿用本次授权图谱上重算且与历史结果一致的路径，不从历史回答提取站点。
                if len(ids) != len(wanted) or len(ids) != len(codes):
                    previous = Selection()
                elif set(ids) != set(previous.ids):
                    previous = Selection(ids)
        result = self.ask(question, previous)
        rows = [{"code": self.nodes[key].code, "label": self.nodes[key].label, "type": self.nodes[key].type}
                for key in result.ids[:self.limit]]
        return {"mode": "related", "nodes": rows, "rows": rows, "count": len(result.ids), "status": result.status,
                "answer": result.answer, "evidence": result.evidence, "deviceCounts": result.device_counts,
                "directAnswer": result.direct_answer}
