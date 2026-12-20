package com.ontology.platform.client;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.AppProperties;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * pgvector 向量数据库 JDBC 客户端。
 *
 * <p>职责：直接通过 JDBC 连接 PostgreSQL（pgvector 扩展）向量库，提供连通性探测与按租户统计向量分块数量的能力。</p>
 *
 * <p>主要依赖：{@link AppProperties#getPgvector()} 提供的主机、端口、库名与登录凭证。
 * 每次操作都新建连接并即时关闭（try-with-resources），不维护连接池。</p>
 *
 * <p>说明：本类不提供 HTTP 接口，属于基础设施客户端组件。</p>
 */
@Component
public class VectorJdbc {

    /** 应用配置属性，提供 pgvector 连接信息。 */
    private final AppProperties properties;

    /**
     * 构造器注入配置属性。
     *
     * @param properties 应用配置属性
     */
    public VectorJdbc(AppProperties properties) {
        this.properties = properties;
    }

    /**
     * 拼接 PostgreSQL JDBC 连接 URL。
     *
     * <p>格式：{@code jdbc:postgresql://host:port/db}。</p>
     *
     * @return JDBC 连接 URL
     */
    private String jdbcUrl() {
        AppProperties.Pgvector pg = properties.getPgvector();
        return "jdbc:postgresql://" + pg.getHost() + ":" + pg.getPort() + "/" + pg.getDb();
    }

    /**
     * 探测 pgvector 数据库是否可用。
     *
     * <p>设置登录超时 3 秒，建立连接并执行 {@code SELECT 1} 验证连通性。</p>
     *
     * @throws BusinessException 连接或查询失败时抛出，错误码 50050，HTTP 状态 502
     */
    public void ping() {
        // 登录超时 3 秒，避免不可达时长时间阻塞
        DriverManager.setLoginTimeout(3);
        try (Connection conn = DriverManager.getConnection(jdbcUrl(), properties.getPgvector().getUser(), properties.getPgvector().getPassword());
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT 1")) {
            rs.next();
        } catch (Exception e) {
            throw new BusinessException(50050, "pgvector 服务不可用：" + e.getMessage(), 502);
        }
    }

    /**
     * 统计指定租户在向量表中的分块数量。
     *
     * <p>执行 {@code SELECT COUNT(*) FROM kb_chunk_vector WHERE tenant_id = ?}。</p>
     *
     * <p>容错：查询异常时返回 0，不向上抛出异常。</p>
     *
     * @param tenantId 租户 ID
     * @return 该租户的向量分块数量；查询失败时返回 0
     */
    public int countChunks(String tenantId) {
        // 登录超时 3 秒
        DriverManager.setLoginTimeout(3);
        try (Connection conn = DriverManager.getConnection(jdbcUrl(), properties.getPgvector().getUser(), properties.getPgvector().getPassword());
             java.sql.PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM kb_chunk_vector WHERE tenant_id = ?")) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
            return 0;
        } catch (Exception e) {
            return 0;
        }
    }
}
