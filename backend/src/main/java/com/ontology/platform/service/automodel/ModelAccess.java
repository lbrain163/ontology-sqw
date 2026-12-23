package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.PublicSandbox;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The local platform has one tenant. Never use ContextUtil's fallback identity. */
@Component
public class ModelAccess {
    private final HttpServletRequest request;
    private final PublicSandbox sandbox;
    private final JdbcTemplate db;
    private final boolean active;

    public ModelAccess(HttpServletRequest request, PublicSandbox sandbox, JdbcTemplate db,
                       @Value("${AUTO_MODEL_ENABLED:false}") boolean active) {
        this.request = request;
        this.sandbox = sandbox;
        this.db = db;
        this.active = active;
    }

    public String tenant() { return String.valueOf(request.getAttribute("tenantId")); }
    public String user() { return String.valueOf(request.getAttribute("userId")); }

    private boolean authorized() {
        return !sandbox.enabled() && "system".equals(request.getAttribute("roleCode"))
                && "default".equals(tenant()) && user().matches("[1-9][0-9]{0,18}")
                && Integer.valueOf(1).equals(db.queryForObject(
                "SELECT COUNT(*) FROM sys_user WHERE id=? AND role_code='system' AND status='正常'",
                Integer.class, user()));
    }

    public boolean enabled() { return active && authorized(); }

    public void requireAdmin() {
        sandbox.requireCustomConnection();
        if (!authorized()) throw new BusinessException(40300, "仅系统管理员可使用数据源建模", 403);
    }

    public void require() {
        requireAdmin();
        if (!active) throw new BusinessException(50300, "本机尚未启用数据源建模", 503);
    }
}
