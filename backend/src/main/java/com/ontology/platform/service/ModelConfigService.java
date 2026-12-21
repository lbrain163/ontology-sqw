package com.ontology.platform.service;

import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.PublicSandbox;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型市场配置读取：把 agent_model 中可用的模型配置转换为 ai-service 可用的运行时参数。
 * <p>
 * 职责：
 * <ul>
 *   <li>从 {@code agent_model} 表读取已启用的模型记录（名称、厂商、Endpoint、API Key、温度、角色等）；</li>
 *   <li>过滤掉 Endpoint 为空或 API Key 仍为演示占位值的无效配置；</li>
 *   <li>解析默认对话模型配置、默认 Embedding 模型配置以及按智能体所选模型名解析指定配置；</li>
 *   <li>将数据库行转换为 ai-service 接口约定的运行时参数 Map（包含 {@code apiKey}/{@code key}/{@code temperature}/{@code role} 等字段）。</li>
 * </ul>
 * 主要依赖：{@link JdbcTemplate}（访问 {@code agent_model} 表）、{@link JsonUtil}（安全读取字段）。
 * 涉及数据表：{@code agent_model}。
 * 外部服务：本类不直接发起远程调用，输出配置由上层（AgentService、WorkflowService、QaService、AppService）
 * 放入请求载荷传给 ai-service（如 {@code /api/ai/agent/chat}、{@code /api/ai/rag/ask}、
 * {@code /api/ai/workflow/run}、{@code /api/ai/recall}、{@code /api/ai/alarm/judge}）。
 * 注意：本类为只读配置解析服务，不写入数据库、不记录审计日志。
 */
@Service
public class ModelConfigService {

    /** JDBC 模板，用于查询 {@code agent_model} 表。 */
    private final JdbcTemplate jdbc;
    private final PublicSandbox sandbox;

    /**
     * 构造模型配置服务。
     *
     * @param jdbc Spring 注入的 JDBC 模板
     */
    public ModelConfigService(JdbcTemplate jdbc, PublicSandbox sandbox) {
        this.jdbc = jdbc;
        this.sandbox = sandbox;
    }

    /**
     * 判断 API Key 是否为“可用密钥”。
     * <p>
     * 判定规则：null、空白、包含掩码 {@code "****"}（前端脱敏回显值）或等于 {@code "placeholder"}
     * （不区分大小写）的密钥均视为不可用，避免用占位值调用真实模型接口。
     *
     * @param key 待校验的 API Key
     * @return {@code true} 表示密钥看起来是真实可用的；{@code false} 表示为空或占位值
     */
    public static boolean usableKey(String key) {
        if (key == null) {
            return false;
        }
        String trimmed = key.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        // 过滤前端脱敏掩码与演示占位值，防止将无效密钥传递给 ai-service
        return !trimmed.contains("****") && !trimmed.equalsIgnoreCase("placeholder");
    }

    /**
     * 将 {@code agent_model} 表的一行记录转换为 ai-service 可消费的运行时配置 Map。
     * <p>
     * 输出字段：{@code id}、{@code name}、{@code provider}、{@code endpoint}、
     * {@code apiKey} 与 {@code key}（同值，兼容不同接口字段命名）、{@code temperature}、{@code role}。
     * 空字段统一转为空字符串，避免序列化出 null。
     *
     * @param row {@code agent_model} 查询结果行（不能为空）
     * @return 运行时模型配置 Map（保持插入顺序）
     */
    public Map<String, Object> toRuntimeConfig(Map<String, Object> row) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("id", row.get("id"));
        cfg.put("name", row.get("name"));
        cfg.put("provider", row.get("provider") == null ? "" : row.get("provider"));
        cfg.put("endpoint", row.get("endpoint") == null ? "" : row.get("endpoint"));
        String key = row.get("api_key") == null ? "" : String.valueOf(row.get("api_key"));
        // 同时输出 apiKey 与 key 两个字段，兼容 ai-service 不同调用场景的字段命名
        cfg.put("apiKey", key);
        cfg.put("key", key);
        cfg.put("temperature", row.get("temperature") == null ? "" : row.get("temperature"));
        cfg.put("role", row.get("role_type") == null ? "" : row.get("role_type"));
        return cfg;
    }

    /**
     * 读取所有可用的模型配置集合，供 ai-service 在多模型路由/降级时使用。
     * <p>
     * 仅包含 {@code enabled = 1} 且 Endpoint 非空、API Key 可用的记录；结果以模型名称（{@code name}）为键，
     * 值为 {@link #toRuntimeConfig(Map)} 生成的运行时配置。
     *
     * @return 模型名称 → 运行时配置 的有序 Map；无可用模型时返回空 Map（不会返回 null）
     */
    public Map<String, Object> usableConfigs() {
        if (sandbox.enabled()) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM agent_model WHERE enabled = 1 ORDER BY id");
        for (Map<String, Object> row : rows) {
            String endpoint = JsonUtil.str(row, "endpoint");
            String key = row.get("api_key") == null ? "" : String.valueOf(row.get("api_key"));
            // 跳过未配置 Endpoint 或密钥为占位值的模型
            if (endpoint.isBlank() || !usableKey(key)) {
                continue;
            }
            String name = String.valueOf(row.get("name"));
            result.put(name, toRuntimeConfig(row));
        }
        return result;
    }

    /**
     * 解析默认对话模型配置。
     * <p>
     * 选择顺序：
     * <ol>
     *   <li>优先取 {@code enabled = 1 AND role_type = '默认'} 中 id 最小的一条；</li>
     *   <li>若不存在默认角色，则回退到 {@code enabled = 1} 中 id 最小的一条；</li>
     *   <li>校验 Endpoint 与 API Key 可用性，不满足则返回 {@code null}。</li>
     * </ol>
     *
     * @return 默认模型的运行时配置；无可用配置时返回 {@code null}
     */
    public Map<String, Object> defaultConfig() {
        if (sandbox.enabled()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM agent_model WHERE enabled = 1 AND role_type = '默认' ORDER BY id LIMIT 1");
        if (rows.isEmpty()) {
            // 未指定“默认”角色时，退而选择最早启用的一条模型配置
            rows = jdbc.queryForList("SELECT * FROM agent_model WHERE enabled = 1 ORDER BY id LIMIT 1");
        }
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.get(0);
        String endpoint = JsonUtil.str(row, "endpoint");
        String key = row.get("api_key") == null ? "" : String.valueOf(row.get("api_key"));
        if (endpoint.isBlank() || !usableKey(key)) {
            return null;
        }
        return toRuntimeConfig(row);
    }

    /**
     * 解析默认 Embedding（向量化）模型配置，供 RAG 召回、知识入库、告警研判证据检索等场景使用。
     * <p>
     * 候选记录条件：{@code enabled = 1}，且角色类型属于 {@code 检索/Embedding/embedding}，
     * 或名称包含 {@code embedding}/{@code bge}/{@code 向量}（不区分大小写部分匹配）；
     * 按 id 升序取第一条 Endpoint 非空且 API Key 可用的记录。
     *
     * @return Embedding 模型运行时配置；未找到可用配置时返回 {@code null}
     */
    public Map<String, Object> defaultEmbeddingConfig() {
        if (sandbox.enabled()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM agent_model WHERE enabled = 1 AND (role_type IN ('检索','Embedding','embedding') " +
                        "OR LOWER(name) LIKE '%embedding%' OR LOWER(name) LIKE '%bge%' OR name LIKE '%向量%') ORDER BY id");
        for (Map<String, Object> row : rows) {
            String endpoint = JsonUtil.str(row, "endpoint");
            String key = row.get("api_key") == null ? "" : String.valueOf(row.get("api_key"));
            if (!endpoint.isBlank() && usableKey(key)) {
                return toRuntimeConfig(row);
            }
        }
        return null;
    }

    /**
     * 按智能体指定的模型名称解析运行时模型配置。
     * <p>
     * 解析规则：
     * <ul>
     *   <li>模型名为空、{@code "默认"} 或 {@code "default"}（忽略大小写）时，委托 {@link #defaultConfig()}；</li>
     *   <li>否则在 {@code enabled = 1} 中按 {@code name} 精确匹配取 id 最小的一条；</li>
     *   <li>校验 Endpoint 与 API Key 可用性，不满足或未匹配到则返回 {@code null}。</li>
     * </ul>
     *
     * @param model 智能体配置或请求中指定的模型名称，可为 {@code null}/空
     * @return 匹配到的模型运行时配置；未匹配或不可用时返回 {@code null}
     */
    public Map<String, Object> resolveForAgent(String model) {
        if (sandbox.enabled()) {
            return null;
        }
        String name = model == null ? "" : model.trim();
        // 空名称或“默认/default”统一回落到默认模型解析
        if (name.isEmpty() || "默认".equals(name) || "default".equalsIgnoreCase(name)) {
            return defaultConfig();
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM agent_model WHERE enabled = 1 AND name = ? ORDER BY id LIMIT 1", name);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.get(0);
        String endpoint = JsonUtil.str(row, "endpoint");
        String key = row.get("api_key") == null ? "" : String.valueOf(row.get("api_key"));
        if (endpoint.isBlank() || !usableKey(key)) {
            return null;
        }
        return toRuntimeConfig(row);
    }
}
