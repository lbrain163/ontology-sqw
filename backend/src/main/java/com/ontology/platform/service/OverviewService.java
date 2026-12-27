package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
     *   <li>{@code businessGraph}：当前租户的对象实例数（含子类）与关系实例数；</li>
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
        int chunks = count("SELECT COUNT(*) FROM kb_chunk");
        int apps = count("SELECT COUNT(*) FROM app_def");
        int agents = count("SELECT COUNT(*) FROM biz_agent");
        int workflows = count("SELECT COUNT(*) FROM wf_def");
        int pendingApprovals = count("SELECT COUNT(*) FROM wf_approval WHERE status='待审核'");
        int pendingCandidates = count("SELECT COUNT(*) FROM ext_candidate WHERE status='待复核'");
        // 2. 图谱不可用时保留平台统计，并明确区分“无数据”和“查询失败”。
        Map<String, Object> kpi = new LinkedHashMap<>();
        long triples = graphService.countTriples(tenant);
        try {
            Map<String, Object> concept = graphService.conceptGraph(tenant);
            kpi.put("schemaTriples", JsonUtil.listOfMaps(concept.get("nodes")).size()
                    + JsonUtil.listOfMaps(concept.get("edges")).size());
            summarizeGraph(graphService.instanceCounts(tenant), jdbc.queryForList("SELECT code, parent FROM ont_object_type"),
                    result, kpi);
            kpi.put("triples", triples);
        } catch (BusinessException e) {
            result.put("businessGraph", null);
            result.put("energyMix", List.of());
        }
        // 3. 数据质量评分（无 score 时兜底 92.4）
        Map<String, Object> q = qualityService.stats();
        double qualityScore = q.get("score") == null ? 92.4 : ((Number) q.get("score")).doubleValue();

        // 4. 当前生效本体版本（is_current = 1 的最新一条），无记录时不显示版本号
        List<String> currentVersions = jdbc.queryForList(
                "SELECT version FROM ont_version WHERE is_current = 1 ORDER BY id DESC LIMIT 1", String.class);
        kpi.put("currentVersion", currentVersions.isEmpty() ? null : currentVersions.get(0));
        kpi.put("objectTypes", objectTypes);
        kpi.put("relations", relations);
        kpi.put("attributes", count("SELECT COUNT(*) FROM ont_attribute"));
        kpi.put("rules", count("SELECT COUNT(*) FROM ont_rule"));
        kpi.put("activeAgents", count("SELECT COUNT(*) FROM biz_agent WHERE status='运行中'"));
        kpi.put("agentCalls", jdbc.queryForObject("SELECT COALESCE(SUM(call_count), 0) FROM biz_agent", Long.class));
        kpi.put("openIssues", q.get("openIssues"));
        if (!"readonly".equals(ContextUtil.roleCode())) {
            kpi.put("dataSources", count("SELECT COUNT(*) FROM ds_datasource"));
            kpi.put("mySessions", jdbc.queryForObject(
                    "SELECT COUNT(*) FROM qa_session WHERE tenant_id = ? AND user_id = ?",
                    Integer.class, tenant, ContextUtil.userId()));
        }
        kpi.put("docs", docs);
        kpi.put("chunks", chunks);
        kpi.put("apps", apps);
        kpi.put("agents", agents);
        kpi.put("workflows", workflows);
        kpi.put("qualityScore", qualityScore);
        kpi.put("pendingApprovals", pendingApprovals);
        kpi.put("pendingCandidates", pendingCandidates);
        result.put("kpi", kpi);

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

    private static final List<String> BUSINESS_TYPES = List.of("Customer", "Project", "Site", "Device", "Alarm", "WorkOrder");
    private static final List<String> ENERGY_TYPES = List.of("PvStation", "StorageCabinet", "DieselGen", "SwapCabinet", "ChargePile", "BackupPower");
    private static final List<String> ENERGY_NAMES = List.of("光伏", "储能", "油机", "换电", "充电", "备电");

    // 在内存中复用类型层级。每组实体对每个业务对象最多计一次，能源形态按固定优先级互斥归类。
    static void summarizeGraph(List<Map<String, String>> rows, List<Map<String, Object>> definitions,
                               Map<String, Object> result, Map<String, Object> kpi) {
        var parents = new HashMap<String, String>();
        definitions.forEach(d -> parents.put((String) d.get("code"), (String) d.get("parent")));
        var objects = new LinkedHashMap<String, Long>();
        BUSINESS_TYPES.forEach(type -> objects.put(type, 0L));
        var links = new LinkedHashMap<String, Long>();
        long[] energy = new long[ENERGY_TYPES.size()];
        long instances = 0;
        for (var row : rows) {
            long count = Long.parseLong(row.get("count"));
            if (row.containsKey("relation")) {
                links.put(row.get("relation"), count);
                continue;
            }
            instances += count;
            var types = new HashSet<String>();
            for (String type : row.get("types").split("\\|")) {
                // 兼容 GraphService.isTypeCompatible 的八层上限，并防止循环引用。
                for (int depth = 0; type != null && depth <= 8 && types.add(type); depth++) {
                    type = parents.get(type);
                }
            }
            for (String type : BUSINESS_TYPES) {
                if (types.contains(type)) objects.merge(type, count, Long::sum);
            }
            for (int i = 0; i < energy.length; i++) {
                if (types.contains(ENERGY_TYPES.get(i))) {
                    energy[i] += count;
                    break;
                }
            }
        }
        var mix = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < energy.length; i++) {
            mix.add(Map.of("name", ENERGY_NAMES.get(i), "value", energy[i]));
        }
        kpi.put("instances", instances);
        kpi.put("instanceRelations", links.values().stream().mapToLong(Long::longValue).sum());
        result.put("businessGraph", Map.of("objects", objects, "links", links));
        result.put("energyMix", mix);
    }
}
