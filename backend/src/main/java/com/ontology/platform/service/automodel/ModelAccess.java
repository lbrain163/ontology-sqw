package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.PublicSandbox;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The platform has one tenant. Never use ContextUtil's fallback identity. */
@Component
public class ModelAccess {
    private final HttpServletRequest request;
    private final PublicSandbox sandbox;
    private final JdbcTemplate db;
    private final boolean active;
    private final ScopedClient client;

    public ModelAccess(HttpServletRequest request, PublicSandbox sandbox, JdbcTemplate db,
                       @Value("${AUTO_MODEL_ENABLED:false}") boolean active, ScopedClient client) {
        this.request = request;
        this.sandbox = sandbox;
        this.db = db;
        this.active = active;
        this.client = client;
    }

    public String tenant() { return String.valueOf(request.getAttribute("tenantId")); }
    public String user() { return String.valueOf(request.getAttribute("userId")); }

    boolean managed() { return client.managed(); }

    private boolean authorized() {
        if (!"system".equals(request.getAttribute("roleCode")) || !"default".equals(tenant())
                || !user().matches("[1-9][0-9]{0,18}")) return false;
        if (sandbox.enabled() != managed()) return false;
        if (managed() && (!active || !client.ready() || !"admin".equals(request.getAttribute("username"))))
            return false;
        String query = "SELECT COUNT(*) FROM sys_user WHERE id=? AND role_code='system' AND status='正常'";
        if (managed()) query += " AND BINARY username='admin'";
        return Integer.valueOf(1).equals(db.queryForObject(query,Integer.class,user()));
    }

    public boolean canViewDrafts() { return !sandbox.enabled() || enabled(); }

    public boolean enabled() { return active && authorized(); }

    public void requireAdmin() {
        if (!managed()) sandbox.requireCustomConnection();
        if (!authorized()) throw new BusinessException(40300, "仅系统管理员可使用数据源建模", 403);
    }

    void requireHistory() {
        require();
        sandbox.requireCustomConnection();
    }

    public void require() {
        requireAdmin();
        if (!active) throw new BusinessException(50300, "尚未启用数据源建模", 503);
    }
}
