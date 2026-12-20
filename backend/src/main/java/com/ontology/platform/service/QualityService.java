package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 数据质量服务。
 *
 * <p>职责：管理质量规则（增删改与启停）、维护质量问题（列表与状态流转）、
 * 执行全量质量检查（读取租户实例图与元数据库，按内置 7 项规则生成问题并重新评分）、提供质量统计。
 *
 * <p>主要依赖：
 * <ul>
 *   <li>{@link JdbcTemplate}：读写 quality_rule、quality_issue，读取 ont_term、ont_object_type、kb_doc</li>
 *   <li>{@link GraphService}：读取租户实例图、判断节点类型兼容（沿本体父类追溯）</li>
 *   <li>{@link AuditService}：记录规则与问题操作审计日志</li>
 * </ul>
 *
 * <p>问题状态取值：待处理、处理中、已修复、已忽略。评分规则：单条规则得分 = max(60, 100 - 未关闭问题数 * 12)，
 * 综合得分为各分类平均分的再平均。
 */
@Service
public class QualityService {

    /** 平台元数据库访问模板 */
    private final JdbcTemplate jdbc;
    /** 图谱服务：读取实例图与类型兼容判断 */
    private final GraphService graphService;
    /** 审计日志服务 */
    private final AuditService auditService;

    /**
     * 构造注入依赖。
     *
     * @param jdbc         平台元数据库 JdbcTemplate
     * @param graphService 图谱服务
     * @param auditService 审计日志服务
     */
    public QualityService(JdbcTemplate jdbc, GraphService graphService, AuditService auditService) {
        this.jdbc = jdbc;
        this.graphService = graphService;
        this.auditService = auditService;
    }

    /**
     * 查询所有质量规则。
     *
     * @return 规则列表，包含 id、name、category、targetType、expr、level、on（是否启用）、desc、score（最近评分）
     */
    public List<Map<String, Object>> listRules() {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM quality_rule ORDER BY id");
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("name", r.get("name"));
            m.put("category", r.get("category"));
            m.put("targetType", r.get("target_type"));
            m.put("expr", r.get("expression"));
            m.put("level", r.get("level"));
            m.put("on", ((Number) r.get("enabled")).intValue() == 1);
            m.put("desc", r.get("description"));
            m.put("score", r.get("last_score"));
            result.add(m);
        }
        return result;
    }

    /**
     * 新增或更新质量规则。
     *
     * <p>兼容字段别名：expr/expression、on/enabled、desc/description。
     * 副作用：写 quality_rule 并记录审计日志。
     *
     * @param id   规则主键，大于 0 表示更新
     * @param body 规则数据
     * @return 保存后的规则视图
     * @throws BusinessException 名称为空时抛出 47000
     */
    public Map<String, Object> saveRule(long id, Map<String, Object> body) {
        String name = JsonUtil.str(body, "name");
        if (name.isEmpty()) {
            throw new BusinessException(47000, "质量规则名称不能为空");
        }
        String category = JsonUtil.str(body, "category", "本体模型");
        String targetType = JsonUtil.str(body, "targetType", "object");
        String expr = JsonUtil.str(body, "expr", JsonUtil.str(body, "expression", ""));
        String level = JsonUtil.str(body, "level", "中");
        boolean on = JsonUtil.bool(body, "on", JsonUtil.bool(body, "enabled", true));
        String desc = JsonUtil.str(body, "desc", JsonUtil.str(body, "description", ""));
        if (id > 0) {
            jdbc.update("UPDATE quality_rule SET name=?, category=?, target_type=?, expression=?, level=?, enabled=?, description=? WHERE id=?",
                    name, category, targetType, expr, level, on ? 1 : 0, desc, id);
        } else {
            jdbc.update("INSERT INTO quality_rule (name, category, target_type, expression, level, enabled, description) VALUES (?,?,?,?,?,?,?)",
                    name, category, targetType, expr, level, on ? 1 : 0, desc);
        }
        auditService.log(id > 0 ? "更新质量规则" : "新建质量规则", name, "成功", "");
        return listRules().stream().filter(r -> name.equals(r.get("name"))).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 删除质量规则。
     *
     * @param id 规则主键
     */
    public void deleteRule(long id) {
        jdbc.update("DELETE FROM quality_rule WHERE id = ?", id);
    }

    /**
     * 切换质量规则启用状态（启用变停用、停用变启用）。
     *
     * @param id 规则主键
     * @return 更新后的规则视图
     */
    public Map<String, Object> toggleRule(long id) {
        // 使用 SQL 表达式直接翻转 enabled 字段（1 <-> 0）
        jdbc.update("UPDATE quality_rule SET enabled = IF(enabled = 1, 0, 1) WHERE id = ?", id);
        return listRules().stream().filter(r -> ((Number) r.get("id")).longValue() == id).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 查询质量问题列表，可按状态过滤，按 id 倒序最多 200 条。
     *
     * @param status 问题状态（null、空或 all 表示不过滤）
     * @return 问题列表，包含 id、ruleId、ruleName、target、desc、level、status、createdAt
     */
    public List<Map<String, Object>> listIssues(String status) {
        StringBuilder sql = new StringBuilder(
                "SELECT id, rule_id, rule_name, target_name, issue_desc, level, status, " +
                        "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at FROM quality_issue WHERE 1=1 ");
        List<Object> args = new ArrayList<>();
        if (status != null && !status.isBlank() && !"all".equals(status)) {
            sql.append("AND status = ? ");
            args.add(status);
        }
        sql.append("ORDER BY id DESC LIMIT 200");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r.get("id"));
            m.put("ruleId", r.get("rule_id"));
            m.put("ruleName", r.get("rule_name"));
            m.put("target", r.get("target_name"));
            m.put("desc", r.get("issue_desc"));
            m.put("level", r.get("level"));
            m.put("status", r.get("status"));
            m.put("createdAt", r.get("created_at"));
            result.add(m);
        }
        return result;
    }

    /**
     * 更新质量问题状态（问题流转）。
     *
     * @param id   问题主键
     * @param body 请求体，status 必须为 待处理/处理中/已修复/已忽略 之一
     * @return 更新后的问题视图
     * @throws BusinessException 状态为空（47001）或状态值不支持（47002）
     */
    public Map<String, Object> updateIssue(long id, Map<String, Object> body) {
        String status = JsonUtil.str(body, "status");
        if (status.isEmpty()) {
            throw new BusinessException(47001, "状态不能为空");
        }
        // 状态白名单校验
        if (!List.of("待处理", "处理中", "已修复", "已忽略").contains(status)) {
            throw new BusinessException(47002, "不支持的问题状态：" + status);
        }
        jdbc.update("UPDATE quality_issue SET status = ? WHERE id = ?", status, id);
        auditService.log("更新质量问题状态", String.valueOf(id), "成功", status);
        return listIssues("all").stream().filter(i -> ((Number) i.get("id")).longValue() == id).findFirst().orElse(new LinkedHashMap<>());
    }

    /**
     * 幂等地新增质量问题：若同一规则+同一目标已存在「待处理」或「处理中」的问题则跳过。
     *
     * @param ruleId   规则主键（可为 null，如文档索引健康检查未对应规则表记录）
     * @param ruleName 规则名称
     * @param target   问题对象描述（如「点位 xxx」）
     * @param desc     问题详情
     * @param level    严重级别（高/中/低）
     */
    private void addIssueIfAbsent(Long ruleId, String ruleName, String target, String desc, String level) {
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM quality_issue WHERE rule_name = ? AND target_name = ? AND status IN ('待处理','处理中')",
                Integer.class, ruleName, target);
        if (exists == null || exists == 0) {
            jdbc.update("INSERT INTO quality_issue (rule_id, rule_name, target_name, issue_desc, level, status) VALUES (?,?,?,?,?,?)",
                    ruleId, ruleName, target, desc, level, "待处理");
        }
    }

    /**
     * 执行全量质量检查：依次运行 7 项内置检查生成问题，然后重新计算各规则与综合得分。
     *
     * <p>内置检查项：
     * <ol>
     *   <li>点位-设备挂载完整性：Site 类型节点必须存在 mount/挂载于 出边</li>
     *   <li>电价方案唯一性：PricePlan 节点按 siteId|month 分组，同组多于 1 条即报问题</li>
     *   <li>项目状态一致性：organize 边两端节点 status 均非空且不一致时报问题</li>
     *   <li>设备点号映射：Device 类型节点缺少 pointNo 属性时报问题</li>
     *   <li>工单来源合法性：WorkOrder 节点 source 非 Alarm/Inspection 时报问题</li>
     *   <li>术语同义词冲突：ont_term 中同义词被多个术语共用时报问题</li>
     *   <li>知识文档索引状态：kb_doc 状态为解析失败或索引失败时报问题</li>
     * </ol>
     *
     * <p>评分：规则得分 = max(60, 100 - 未关闭问题数 * 12) 保留 1 位小数并回写 quality_rule.last_score；
     * 各分类得分为该分类下规则得分平均；综合得分为各分类得分平均（无分类时 100）。
     *
     * <p>副作用：向 quality_issue 新增问题、更新 quality_rule.last_score、记录审计日志。
     *
     * @return 包含 score、dimensions、checkedRules、issuesCreated、openIssues、issues 的检查结果
     */
    public Map<String, Object> runChecks() {
        // 记录检查前的问题总数，用于统计本次新增问题数
        int createdBefore = count("SELECT COUNT(*) FROM quality_issue");
        // 读取当前租户实例图（最多 2000 个节点）
        Map<String, Object> graph = graphService.instanceGraph(ContextUtil.tenantId(), null, 2000);
        List<Map<String, Object>> nodes = JsonUtil.listOfMaps(graph.get("nodes"));
        List<Map<String, Object>> edges = JsonUtil.listOfMaps(graph.get("edges"));
        Map<String, Map<String, Object>> nodeMap = new LinkedHashMap<>();
        for (Map<String, Object> n : nodes) {
            nodeMap.put(String.valueOf(n.get("id")), n);
        }
        // 构建 规则名 -> 规则ID 映射，便于把生成的问题关联到规则记录
        Map<String, String> ruleNames = new HashMap<>();
        Map<String, Long> ruleIds = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, name, category, level FROM quality_rule")) {
            ruleNames.put(String.valueOf(r.get("id")), String.valueOf(r.get("name")));
            ruleIds.put(String.valueOf(r.get("name")), ((Number) r.get("id")).longValue());
        }

        // 1. 点位必须挂载设备
        String rule1 = "点位-设备挂载完整性";
        for (Map<String, Object> n : nodes) {
            // 仅检查兼容 Site 类型的节点（含其子类）
            if (!graphService.isTypeCompatible(String.valueOf(n.get("type")), "Site")) {
                continue;
            }
            String id = String.valueOf(n.get("id"));
            // 是否存在以该点位为起点、关系为 mount 或标签为「挂载于」的边
            boolean hasMount = edges.stream().anyMatch(e -> id.equals(String.valueOf(e.get("source")))
                    && ("mount".equals(String.valueOf(e.get("relationKey"))) || "挂载于".equals(String.valueOf(e.get("label")))));
            if (!hasMount) {
                addIssueIfAbsent(ruleIds.get(rule1), rule1, "点位 " + n.get("label"), "点位 " + n.get("label") + " 未挂载任何设备", "高");
            }
        }

        // 2. 电价方案唯一性（按点位+月份分组）
        String rule2 = "电价方案唯一性";
        Map<String, Integer> planCounts = new HashMap<>();
        for (Map<String, Object> n : nodes) {
            if (!"PricePlan".equals(String.valueOf(n.get("type")))) {
                continue;
            }
            Map<String, Object> props = JsonUtil.asMap(n.get("props"));
            String key = String.valueOf(props.get("siteId")) + "|" + String.valueOf(props.get("month"));
            planCounts.merge(key, 1, Integer::sum);
        }
        for (Map.Entry<String, Integer> e : planCounts.entrySet()) {
            if (e.getValue() > 1) {
                addIssueIfAbsent(ruleIds.get(rule2), rule2, "电价分组 " + e.getKey(), "同一月份存在 " + e.getValue() + " 个生效电价方案", "高");
            }
        }

        // 3. 项目状态与点位状态一致
        String rule3 = "项目状态一致性";
        for (Map<String, Object> e : edges) {
            String relationKey = String.valueOf(e.get("relationKey"));
            if (!"organize".equals(relationKey)) {
                continue;
            }
            // organize 边：项目 -> 点位
            Map<String, Object> project = nodeMap.get(String.valueOf(e.get("source")));
            Map<String, Object> site = nodeMap.get(String.valueOf(e.get("target")));
            if (project == null || site == null) {
                continue;
            }
            Map<String, Object> pp = JsonUtil.asMap(project.get("props"));
            Map<String, Object> sp = JsonUtil.asMap(site.get("props"));
            String ps = String.valueOf(pp.getOrDefault("status", ""));
            String ss = String.valueOf(sp.getOrDefault("status", ""));
            if (!ps.isBlank() && !ss.isBlank() && !ps.equals(ss)) {
                addIssueIfAbsent(ruleIds.get(rule3), rule3, "项目 " + project.get("label"),
                        "项目状态「" + ps + "」与点位状态「" + ss + "」不一致", "中");
            }
        }

        // 4. 设备点号映射
        String rule4 = "设备点号映射";
        for (Map<String, Object> n : nodes) {
            if (!graphService.isTypeCompatible(String.valueOf(n.get("type")), "Device")) {
                continue;
            }
            Map<String, Object> props = JsonUtil.asMap(n.get("props"));
            Object pointNo = props.get("pointNo");
            if (pointNo == null || String.valueOf(pointNo).isBlank()) {
                addIssueIfAbsent(ruleIds.get(rule4), rule4, "设备 " + n.get("label"), "设备 " + n.get("label") + " 缺少点号映射", "中");
            }
        }

        // 5. 工单来源合法性
        String rule5 = "工单来源合法性";
        for (Map<String, Object> n : nodes) {
            if (!"WorkOrder".equals(String.valueOf(n.get("type")))) {
                continue;
            }
            Map<String, Object> props = JsonUtil.asMap(n.get("props"));
            String source = String.valueOf(props.getOrDefault("source", ""));
            if (!"Alarm".equalsIgnoreCase(source) && !"Inspection".equalsIgnoreCase(source)) {
                addIssueIfAbsent(ruleIds.get(rule5), rule5, "工单 " + n.get("label"),
                        "工单 " + n.get("label") + " 来源不合法：" + (source.isBlank() ? "空" : source), "低");
            }
        }

        // 6. 术语同义词冲突
        String rule6 = "术语同义词冲突";
        Map<String, Set<String>> synonymOwners = new HashMap<>();
        for (Map<String, Object> t : jdbc.queryForList("SELECT name, synonyms FROM ont_term")) {
            String termName = String.valueOf(t.get("name"));
            String syn = t.get("synonyms") == null ? "" : String.valueOf(t.get("synonyms"));
            // 同义词字段按中英文逗号、顿号、分号切分
            for (String s : syn.split("[,，、;；]")) {
                String token = s.trim();
                if (token.isEmpty()) {
                    continue;
                }
                synonymOwners.computeIfAbsent(token, k -> new HashSet<>()).add(termName);
            }
        }
        for (Map.Entry<String, Set<String>> e : synonymOwners.entrySet()) {
            if (e.getValue().size() > 1) {
                addIssueIfAbsent(ruleIds.get(rule6), rule6, "同义词 " + e.getKey(),
                        "同义词「" + e.getKey() + "」同时指向多个术语：" + String.join("、", e.getValue()), "低");
            }
        }

        // 7. 知识文档索引健康
        String docRule = "知识文档索引状态";
        for (Map<String, Object> d : jdbc.queryForList("SELECT id, name, status, error_msg FROM kb_doc WHERE status IN ('解析失败','索引失败')")) {
            addIssueIfAbsent(null, docRule, "文档 " + d.get("name"),
                    "文档「" + d.get("name") + "」状态异常：" + (d.get("error_msg") == null ? d.get("status") : d.get("error_msg")), "高");
        }

        // 统计本次检查新增的问题数量
        int createdAfter = count("SELECT COUNT(*) FROM quality_issue");
        int issuesCreated = Math.max(0, createdAfter - createdBefore);

        // 重新评分：逐规则计算得分并回写 last_score，同时按分类汇总
        List<Map<String, Object>> dimensions = new ArrayList<>();
        Map<String, List<Double>> catScores = new LinkedHashMap<>();
        for (Map<String, Object> rule : jdbc.queryForList("SELECT id, name, category, enabled FROM quality_rule ORDER BY id")) {
            long rid = ((Number) rule.get("id")).longValue();
            String rname = String.valueOf(rule.get("name"));
            // 统计该规则下未关闭（待处理/处理中）的问题数
            Integer open = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM quality_issue WHERE rule_id = ? AND status IN ('待处理','处理中')", Integer.class, rid);
            // 单规则得分：每有一条未关闭问题扣 12 分，最低 60 分，保留 1 位小数
            double score = Math.max(60.0, 100.0 - (open == null ? 0 : open) * 12.0);
            score = Math.round(score * 10) / 10.0;
            jdbc.update("UPDATE quality_rule SET last_score = ? WHERE id = ?", score, rid);
            String cat = String.valueOf(rule.get("category"));
            catScores.computeIfAbsent(cat, k -> new ArrayList<>()).add(score);
        }
        double total = 0;
        int catCount = 0;
        // 按分类求平均分，构建维度得分
        for (Map.Entry<String, List<Double>> e : catScores.entrySet()) {
            double avg = e.getValue().stream().mapToDouble(Double::doubleValue).average().orElse(100.0);
            avg = Math.round(avg * 10) / 10.0;
            Map<String, Object> dim = new LinkedHashMap<>();
            dim.put("name", e.getKey());
            dim.put("score", avg);
            dimensions.add(dim);
            total += avg;
            catCount++;
        }
        // 综合得分 = 各分类平均分的再平均
        double overall = catCount == 0 ? 100.0 : Math.round(total / catCount * 10) / 10.0;
        int openIssues = count("SELECT COUNT(*) FROM quality_issue WHERE status IN ('待处理','处理中')");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("score", overall);
        result.put("dimensions", dimensions);
        result.put("checkedRules", catScores.values().stream().mapToInt(List::size).sum());
        result.put("issuesCreated", issuesCreated);
        result.put("openIssues", openIssues);
        result.put("issues", listIssues("all"));
        auditService.log("执行质量规则检查", "全量质量检查", "成功", "新增问题 " + issuesCreated + " 条，综合得分 " + overall);
        return result;
    }

    /**
     * 质量统计：综合得分（已评分规则平均分，默认 92.4）、规则数、未关闭/已修复/今日新增问题数、
     * 问题列表以及按规则分类聚合的维度得分（未评分规则按 95 计）。
     *
     * @return 统计结果
     */
    public Map<String, Object> stats() {
        List<Double> scores = jdbc.queryForList("SELECT last_score FROM quality_rule WHERE last_score > 0", Double.class);
        // 无已评分规则时返回默认得分 92.4
        double overall = scores.isEmpty() ? 92.4 : scores.stream().mapToDouble(Double::doubleValue).average().orElse(92.4);
        overall = Math.round(overall * 10) / 10.0;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("score", overall);
        result.put("rules", count("SELECT COUNT(*) FROM quality_rule"));
        result.put("openIssues", count("SELECT COUNT(*) FROM quality_issue WHERE status IN ('待处理','处理中')"));
        result.put("fixedIssues", count("SELECT COUNT(*) FROM quality_issue WHERE status = '已修复'"));
        result.put("todayIssues", count("SELECT COUNT(*) FROM quality_issue WHERE DATE(created_at) = CURDATE()"));
        result.put("issues", listIssues("all"));
        List<Map<String, Object>> dimensions = new ArrayList<>();
        // 按规则分类求平均分，未评分（<=0）的规则以 95 分参与平均
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT category, COALESCE(AVG(CASE WHEN last_score > 0 THEN last_score ELSE 95 END), 95) AS score FROM quality_rule GROUP BY category")) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("name", r.get("category"));
            d.put("score", Math.round(((Number) r.get("score")).doubleValue() * 10) / 10.0);
            dimensions.add(d);
        }
        result.put("dimensions", dimensions);
        return result;
    }

    /**
     * 执行 COUNT 类 SQL 并返回 int 结果，null 视为 0。
     *
     * @param sql 已确定无用户输入的统计 SQL
     * @return 计数值
     */
    private int count(String sql) {
        Integer c = jdbc.queryForObject(sql, Integer.class);
        return c == null ? 0 : c;
    }
}
