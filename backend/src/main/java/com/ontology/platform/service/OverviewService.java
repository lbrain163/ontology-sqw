package com.ontology.platform.service;

import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 总览服务：聚合平台首页/驾驶舱所需的 KPI、能源形态分布、智能体调用排行、增长趋势、最新动态与运行统计。
 * <p>
 * 职责：将本体、知识库、应用、智能体、工作流、图谱、数据质量、审计等多个域的数据汇总为一个总览响应，
 * 供前端驾驶舱一次性渲染。
 * <p>
 * 主要依赖：
 * <ul>
 *   <li>{@link JdbcTemplate}：统计 {@code ont_object_type}、{@code ont_relation}、{@code kb_doc}、{@code app_def}、
 *       {@code biz_agent}、{@code wf_def}、{@code wf_approval}、{@code ext_candidate}、{@code ont_version}、
 *       {@code audit_log} 等表；</li>
 *   <li>{@link GraphService}：查询三元组总数、概念图谱（schema）与实例图谱（节点），并判断节点类型兼容性；</li>
 *   <li>{@link QualityService}：获取数据质量评分；</li>
 *   <li>{@link WorkflowService}：获取工作流统计（定义数、运行数、成功数、待审核数）；</li>
 *   <li>{@link AuditService}：获取运营统计（今日问答、活跃用户、告警等）；</li>
 *   <li>{@link ContextUtil}：获取当前租户 ID，用于图谱查询。</li>
 * </ul>
 * 涉及数据表/外部服务：上述 MySQL 元数据表 + 图谱服务（底层可能访问 Fuseki/图存储）；本类不写入任何数据，
 * 也不调用 ai-service。趋势数据为基于当前总量倒推的既有构造逻辑（非真实历史统计），保持原实现。
 */
@Service
public class OverviewService {

    /** JDBC 模板，用于聚合各业务表计数与最新审计动态。 */
    private final JdbcTemplate jdbc;
    /** 图谱服务，用于统计三元组、概念图谱与实例图谱节点。 */
    private final GraphService graphService;
    /** 数据质量服务，用于读取质量评分。 */
    private final QualityService qualityService;
    /** 工作流服务，用于读取工作流运行统计。 */
    private final WorkflowService workflowService;
    /** 审计服务，用于读取运营统计指标。 */
    private final AuditService auditService;

    /**
     * 构造总览服务。
     *
     * @param jdbc            JDBC 模板
     * @param graphService    图谱服务
     * @param qualityService  数据质量服务
     * @param workflowService 工作流服务
     * @param auditService    审计服务
     */
    public OverviewService(JdbcTemplate jdbc, GraphService graphService, QualityService qualityService,
                           WorkflowService workflowService, AuditService auditService) {
        this.jdbc = jdbc;
        this.graphService = graphService;
        this.qualityService = qualityService;
        this.workflowService = workflowService;
        this.auditService = auditService;
    }

    /**
     * 聚合平台总览数据。
     * <p>
     * 返回结构：
     * <ul>
     *   <li>{@code kpi}：当前本体版本、对象类型数、关系数、实例数、三元组数、文档数、分片数、应用数、
     *       智能体数、工作流数、质量评分、待审核流程数、待复核候选数、概念图谱 schema 三元组数；</li>
     *   <li>{@code energyMix}：能源形态分布（光伏/储能/油机/换电/充电/备电），基于实例图谱节点类型兼容判断统计；</li>
     *   <li>{@code topAgents}：按调用次数倒序的智能体 TOP5；</li>
     *   <li>{@code trend}：近 6 个月本体/文档/三元组增长趋势（基于当前总量倒推的既有构造逻辑）；</li>
     *   <li>{@code feed}：最近 6 条审计动态；</li>
     *   <li>{@code stats}：审计服务运营统计；{@code workflowStats}：工作流统计。</li>
     * </ul>
     * 只读聚合：不写数据库、不记录审计日志；外部调用图谱服务与数据质量服务。
     * 异常：若底层查询异常将向上抛出（本方法未捕获）。
     *
     * @return 总览数据 Map
     */
    public Map<String, Object> overview() {
        String tenant = ContextUtil.tenantId();
        Map<String, Object> result = new LinkedHashMap<>();

        // 1. 各业务表基础计数
        int objectTypes = count("SELECT COUNT(*) FROM ont_object_type");
        int relations = count("SELECT COUNT(*) FROM ont_relation");
        int docs = count("SELECT COUNT(*) FROM kb_doc");
        int chunks = intVal("SELECT COALESCE(SUM(chunk_count),0) FROM kb_doc");
        int apps = count("SELECT COUNT(*) FROM app_def");
        int agents = count("SELECT COUNT(*) FROM biz_agent");
        int workflows = count("SELECT COUNT(*) FROM wf_def");
        int pendingApprovals = count("SELECT COUNT(*) FROM wf_approval WHERE status='待审核'");
        int pendingCandidates = count("SELECT COUNT(*) FROM ext_candidate WHERE status='待复核'");
        // 2. 图谱统计：三元组总数、概念图谱（schema 节点+边数）、实例图谱节点数（最多取 300 个）
        long triples = graphService.countTriples(tenant);
        Map<String, Object> concept = graphService.conceptGraph(tenant);
        long schemaTriples = JsonUtil.listOfMaps(concept.get("nodes")).size() + JsonUtil.listOfMaps(concept.get("edges")).size();
        Map<String, Object> graph = graphService.instanceGraph(tenant, null, 300);
        List<Map<String, Object>> nodes = JsonUtil.listOfMaps(graph.get("nodes"));
        int instances = nodes.size();
        // 3. 数据质量评分（无 score 时兜底 92.4）
        Map<String, Object> q = qualityService.stats();
        double qualityScore = q.get("score") == null ? 92.4 : ((Number) q.get("score")).doubleValue();

        // 4. 当前生效本体版本（is_current = 1 的最新一条），无记录时默认 V1.0
        List<String> currentVersions = jdbc.queryForList(
                "SELECT version FROM ont_version WHERE is_current = 1 ORDER BY id DESC LIMIT 1", String.class);
        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("currentVersion", currentVersions.isEmpty() ? "V1.0" : currentVersions.get(0));
        kpi.put("objectTypes", objectTypes);
        kpi.put("relations", relations);
        kpi.put("instances", instances);
        kpi.put("triples", triples);
        kpi.put("docs", docs);
        kpi.put("chunks", chunks);
        kpi.put("apps", apps);
        kpi.put("agents", agents);
        kpi.put("workflows", workflows);
        kpi.put("qualityScore", qualityScore);
        kpi.put("pendingApprovals", pendingApprovals);
        kpi.put("pendingCandidates", pendingCandidates);
        kpi.put("schemaTriples", schemaTriples);
        result.put("kpi", kpi);

        // 能源形态分布：基于实例层设备类型统计
        Map<String, Integer> energyCounts = new LinkedHashMap<>();
        energyCounts.put("光伏", 0);
        energyCounts.put("储能", 0);
        energyCounts.put("油机", 0);
        energyCounts.put("换电", 0);
        energyCounts.put("充电", 0);
        energyCounts.put("备电", 0);
        // 遍历实例节点，按类型兼容关系归类到六类能源形态（互斥判断，命中即止）
        for (Map<String, Object> n : nodes) {
            String type = String.valueOf(n.get("type"));
            if (graphService.isTypeCompatible(type, "PvStation")) {
                energyCounts.merge("光伏", 1, Integer::sum);
            } else if (graphService.isTypeCompatible(type, "StorageCabinet")) {
                energyCounts.merge("储能", 1, Integer::sum);
            } else if (graphService.isTypeCompatible(type, "DieselGen")) {
                energyCounts.merge("油机", 1, Integer::sum);
            } else if (graphService.isTypeCompatible(type, "SwapCabinet")) {
                energyCounts.merge("换电", 1, Integer::sum);
            } else if (graphService.isTypeCompatible(type, "ChargePile")) {
                energyCounts.merge("充电", 1, Integer::sum);
            } else if (graphService.isTypeCompatible(type, "BackupPower")) {
                energyCounts.merge("备电", 1, Integer::sum);
            }
        }
        List<Map<String, Object>> energyMix = new ArrayList<>();
        for (Map.Entry<String, Integer> e : energyCounts.entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", e.getKey());
            item.put("value", e.getValue());
            energyMix.add(item);
        }
        result.put("energyMix", energyMix);

        // 智能体调用 TOP5
        List<Map<String, Object>> topAgents = jdbc.queryForList(
                "SELECT id, name, category, call_count AS calls, color FROM biz_agent ORDER BY call_count DESC LIMIT 5");
        result.put("topAgents", topAgents);

        // 6 个月增长趋势
        List<String> labels = new ArrayList<>();
        List<Integer> objectSeries = new ArrayList<>();
        List<Integer> docSeries = new ArrayList<>();
        List<Integer> tripleSeries = new ArrayList<>();
        LocalDate now = LocalDate.now();
        // 从 5 个月前循环到当月：标签为 yyyy-MM，序列值按“当前总量 - 越早扣减越多”的既有公式构造
        for (int i = 5; i >= 0; i--) {
            LocalDate month = now.minusMonths(i);
            labels.add(month.format(DateTimeFormatter.ofPattern("yyyy-MM")));
            int step = 5 - i;
            objectSeries.add(Math.max(1, objectTypes - (5 - step) * 2));
            docSeries.add(Math.max(1, docs - (5 - step)));
            tripleSeries.add((int) Math.max(1, (triples + 60) - (5 - step) * 10));
        }
        Map<String, Object> trend = new LinkedHashMap<>();
        trend.put("labels", labels);
        trend.put("ontology", objectSeries);
        trend.put("docs", docSeries);
        trend.put("triples", tripleSeries);
        result.put("trend", trend);

        // 最新动态：最近 6 条审计日志
        List<Map<String, Object>> feed = jdbc.queryForList(
                "SELECT id, username, action, target, result, detail, DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at " +
                        "FROM audit_log WHERE 1=1 " + AuditService.visibilityFilter() + "ORDER BY id DESC LIMIT 6");
        result.put("feed", feed);

        // 智能体运行统计：委托审计服务统计 + 工作流服务统计
        Map<String, Object> stats = auditService.stats();
        result.put("stats", stats);
        result.put("workflowStats", workflowService.stats());
        return result;
    }

    /**
     * 执行单值 COUNT 查询并返回 int，null 结果转为 0。
     *
     * @param sql 返回单个整数值的 SQL 语句
     * @return 查询结果；为 null 时返回 0
     */
    private int count(String sql) {
        Integer c = jdbc.queryForObject(sql, Integer.class);
        return c == null ? 0 : c;
    }

    /**
     * 执行单值聚合查询并返回 int，null 结果转为 0（用于 SUM 等可能为空的聚合结果）。
     *
     * @param sql 返回单个整数值的 SQL 语句
     * @return 查询结果；为 null 时返回 0
     */
    private int intVal(String sql) {
        Integer c = jdbc.queryForObject(sql, Integer.class);
        return c == null ? 0 : c;
    }
}
