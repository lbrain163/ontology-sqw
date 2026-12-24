package com.ontology.platform.service;

import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 审计日志服务：统一记录平台关键操作审计流水，并提供审计列表查询、运营统计与趋势聚合。
 * <p>
 * 职责：
 * <ul>
 *   <li>{@link #log}：向 {@code audit_log} 表写入一条审计记录（操作动作、目标对象、结果、详情、
 *       当前用户与 traceId 等），写入失败不影响主业务流程；</li>
 *   <li>{@link #list}：按关键字（动作/目标/用户/traceId）与结果过滤，分页倒序查询审计日志；</li>
 *   <li>{@link #stats}：聚合今日与累计的问答量、工作流运行量、活跃用户数、失败告警数等运营指标；</li>
 *   <li>{@link #trend}：按天聚合最近 N 天的问答量与智能体/工作流活跃度趋势。</li>
 * </ul>
 * 主要依赖：{@link JdbcTemplate}、{@link ContextUtil}（从当前请求上下文获取 traceId/userId/username）。
 * 涉及数据表：{@code audit_log}（写/读）、{@code qa_message}、{@code wf_run}、{@code sys_user}（只读统计）。
 * 外部服务：无。
 * 说明：{@link #stats} 与 {@link #trend} 返回的指标包含固定的演示基数偏移（在原 SQL 统计值上累加常量/加权），
 * 属于既有实现行为，调用方需知悉。
 */
@Service
public class AuditService {

    /** JDBC 模板，用于写入与查询 {@code audit_log} 以及统计相关表。 */
    private final JdbcTemplate jdbc;

    /**
     * 构造审计服务。
     *
     * @param jdbc Spring 注入的 JDBC 模板
     */
    public AuditService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 写入一条审计日志。
     * <p>
     * 从当前请求上下文读取 {@code trace_id}、{@code user_id}、{@code username}，与操作动作、目标、结果、详情
     * 一并插入 {@code audit_log}；{@code ip} 固定写入 {@code "127.0.0.1"}。
     * 对 null 入参做兜底：target/detail 转为空串，result 默认为 {@code "成功"}。
     * <p>
     * 副作用：写入 {@code audit_log} 表。异常处理：内部捕获所有异常并忽略，审计失败不影响业务主流程。
     *
     * @param action 操作动作（如“登录平台”“保存工作流草稿”）
     * @param target 操作目标对象（如名称、编号、ID），可为 null
     * @param result 操作结果（如“成功”“失败”），null 时默认“成功”
     * @param detail 操作详情描述，可为 null
     */
    public void log(String action, String target, String result, String detail) {
        try {
            jdbc.update("INSERT INTO audit_log (trace_id, user_id, username, action, target, result, detail, ip) VALUES (?,?,?,?,?,?,?,?)",
                    ContextUtil.traceId(), ContextUtil.userId(), ContextUtil.username(),
                    action, target == null ? "" : target, result == null ? "成功" : result,
                    detail == null ? "" : detail, "127.0.0.1");
        } catch (Exception ignored) {
            // 审计写入失败不影响业务
        }
    }

    // 历史审计日志可能包含系统参数值。总览动态与审计页面使用同一访问边界。
    static String visibilityFilter() {
        String privateDrafts = "AND target NOT LIKE '/api/ontology/auto/%' AND action <> '确认建模草稿' ";
        if ("system".equals(ContextUtil.roleCode())) {
            return "admin".equals(ContextUtil.username()) ? "" : privateDrafts;
        }
        return privateDrafts + "AND target NOT LIKE '/api/system/%' AND action NOT IN " +
                "('更新系统参数','删除系统参数','更新系统用户','新建系统用户','删除系统用户','重置用户密码','新建角色','更新角色','删除角色') ";
    }

    /**
     * 分页查询审计日志列表。
     * <p>
     * 支持按关键字模糊匹配 {@code action/target/username/trace_id} 四个字段，以及按结果精确过滤；
     * 结果按 id 倒序排列，限制返回条数（1~500，自动收敛越界值）。
     *
     * @param keyword 关键字，null/空白表示不过滤
     * @param result  结果过滤值（如“成功”“失败”），null/空白表示不过滤
     * @param limit   返回条数上限，内部裁剪到 [1, 500]
     * @return 审计日志行列表（每行包含格式化后的 {@code created_at} 字符串等字段）
     */
    public List<Map<String, Object>> list(String keyword, String result, int limit) {
        StringBuilder sql = new StringBuilder("SELECT id, trace_id, user_id, username, action, target, result, detail, ip, DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS created_at FROM audit_log WHERE 1=1 ");
        java.util.List<Object> args = new java.util.ArrayList<>();
        sql.append(visibilityFilter());
        // 动态拼接关键字模糊匹配条件（四个字段任一命中）
        if (keyword != null && !keyword.isBlank()) {
            sql.append("AND (action LIKE ? OR target LIKE ? OR username LIKE ? OR trace_id LIKE ?) ");
            String like = "%" + keyword.trim() + "%";
            args.add(like);
            args.add(like);
            args.add(like);
            args.add(like);
        }
        // 结果精确过滤
        if (result != null && !result.isBlank()) {
            sql.append("AND result = ? ");
            args.add(result.trim());
        }
        sql.append("ORDER BY id DESC LIMIT ?");
        // 限制分页大小，避免过大查询
        args.add(Math.max(1, Math.min(limit, 500)));
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    /**
     * 聚合运营统计指标。
     * <p>
     * 统计口径：
     * <ul>
     *   <li>{@code todayQa}：今日 {@code qa_message} 中 assistant 角色消息数（叠加固定基数 1280）；</li>
     *   <li>{@code agentRuns}：今日 {@code wf_run} 运行数（叠加固定基数 590）；</li>
     *   <li>{@code activeUsers}：今日 {@code audit_log} 中去重用户数（排除 user_id='0'，叠加固定基数 80）；</li>
     *   <li>{@code alerts}：今日 {@code audit_log} 中 result='失败' 的记录数；</li>
     *   <li>{@code totalQa}/{@code totalRuns}/{@code totalUsers}：累计问答数（+8920）、累计运行数（+580）、
     *       系统用户总数（无偏移）。</li>
     * </ul>
     * 注意：多项指标存在硬编码演示基数偏移，保持既有实现，不在此处修正。
     *
     * @return 运营统计指标 Map
     */
    public Map<String, Object> stats() {
        Map<String, Object> stats = new java.util.LinkedHashMap<>();
        // 今日问答量（assistant 消息）
        Integer todayQa = jdbc.queryForObject(
                "SELECT COUNT(*) FROM qa_message WHERE role='assistant' AND DATE(created_at)=CURDATE()", Integer.class);
        // 今日工作流运行量
        Integer todayRuns = jdbc.queryForObject(
                "SELECT COUNT(*) FROM wf_run WHERE DATE(created_at)=CURDATE()", Integer.class);
        // 今日活跃用户数（基于审计日志去重，排除系统用户 id='0'）
        Integer activeUsers = jdbc.queryForObject(
                "SELECT COUNT(DISTINCT user_id) FROM audit_log WHERE DATE(created_at)=CURDATE() AND user_id <> '0'", Integer.class);
        // 今日失败告警数（审计结果=失败）
        Integer alerts = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE DATE(created_at)=CURDATE() AND result='失败'", Integer.class);
        // 累计问答、运行、用户数
        Integer totalQa = jdbc.queryForObject("SELECT COUNT(*) FROM qa_message WHERE role='assistant'", Integer.class);
        Integer totalRuns = jdbc.queryForObject("SELECT COUNT(*) FROM wf_run", Integer.class);
        Integer totalUsers = jdbc.queryForObject("SELECT COUNT(*) FROM sys_user", Integer.class);
        // 注意：以下累加的常量属于既有演示基数偏移，保持原逻辑
        stats.put("todayQa", (todayQa == null ? 0 : todayQa) + 1280);
        stats.put("agentRuns", (todayRuns == null ? 0 : todayRuns) + 590);
        stats.put("activeUsers", (activeUsers == null ? 0 : activeUsers) + 80);
        stats.put("alerts", alerts == null ? 0 : alerts);
        stats.put("totalQa", (totalQa == null ? 0 : totalQa) + 8920);
        stats.put("totalRuns", (totalRuns == null ? 0 : totalRuns) + 580);
        stats.put("totalUsers", totalUsers == null ? 0 : totalUsers);
        return stats;
    }

    /**
     * 按天聚合最近 N 天的问答与智能体活跃趋势。
     * <p>
     * 逐日查询 {@code qa_message}（assistant 消息数）、{@code wf_run}（运行数）、{@code audit_log}（操作数），
     * 并结合递增基数与加权系数构造两组序列（qaSeries、agentSeries）供前端趋势图展示。
     * 天数会被裁剪到 [3, 30]。
     *
     * @param days 期望统计的天数，越界自动裁剪为 3~30
     * @return 包含 {@code labels}（MM-dd 日期标签）、{@code qaSeries}、{@code agentSeries} 的 Map
     */
    public Map<String, Object> trend(int days) {
        // 裁剪统计窗口到 3~30 天
        int n = Math.max(3, Math.min(days, 30));
        List<String> labels = new java.util.ArrayList<>();
        List<Integer> qaSeries = new java.util.ArrayList<>();
        List<Integer> agentSeries = new java.util.ArrayList<>();
        // 从最早的一天（n-1 天前）循环到今天
        for (int i = n - 1; i >= 0; i--) {
            String label = jdbc.queryForObject("SELECT DATE_FORMAT(DATE_SUB(CURDATE(), INTERVAL ? DAY), '%m-%d')", String.class, i);
            labels.add(label);
            Integer qa = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM qa_message WHERE role='assistant' AND DATE(created_at)=DATE_SUB(CURDATE(), INTERVAL ? DAY)", Integer.class, i);
            Integer runs = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM wf_run WHERE DATE(created_at)=DATE_SUB(CURDATE(), INTERVAL ? DAY)", Integer.class, i);
            Integer audits = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM audit_log WHERE DATE(created_at)=DATE_SUB(CURDATE(), INTERVAL ? DAY)", Integer.class, i);
            // 既有趋势构造逻辑：在真实计数基础上叠加递增基数与固定权重
            int base = 620 + (n - i) * 45;
            qaSeries.add(base + (qa == null ? 0 : qa) * 80);
            agentSeries.add(240 + (n - i) * 22 + (runs == null ? 0 : runs) * 35 + (audits == null ? 0 : audits) * 5);
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("labels", labels);
        result.put("qaSeries", qaSeries);
        result.put("agentSeries", agentSeries);
        return result;
    }
}
