package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.GraphService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.Map;
import java.util.Optional;

/** Shared SQL lock covers all model writers, including the legacy editor and startup. */
@Component
@Transactional(propagation = Propagation.MANDATORY)
public class OntologyWriteGuard {
    private final JdbcTemplate db;
    public OntologyWriteGuard(JdbcTemplate db) { this.db = db; }

    public Optional<Map<String,Object>> lock() {
        db.queryForObject("SELECT id FROM ont_auto_lock WHERE id=1 FOR UPDATE",Integer.class);
        return db.queryForList("SELECT * FROM ont_auto_operation WHERE state='pending' FOR UPDATE").stream().findFirst();
    }

    public void ensureWritable() {
        if (lock().isPresent()) throw pending();
    }

    /** Reacquire the fence after the editor commits. A pending version owns the graph until recovery. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void syncCommittedEdit(Runnable sync) {
        if (lock().isEmpty()) sync.run();
    }

    /** SQL compares version labels, while Fuseki uses their sanitized names. Check both under the writer lock. */
    public void ensureUniqueGraph(String version, Long ownVersionId) {
        String graph = GraphService.versionGraph(version);
        for (var row : db.queryForList("SELECT id,version FROM ont_version")) {
            if (ownVersionId != null && ownVersionId.longValue() == ModelData.number(row,"id")) continue;
            if (graph.equalsIgnoreCase(GraphService.versionGraph(ModelData.str(row,"version"))))
                throw new BusinessException(42010,"版本图与已有版本冲突，请核对版本号：" + row.get("version"));
        }
    }

    static BusinessException pending() {
        return new BusinessException(42031,"有版本尚未同步完成，请先在版本管理中恢复上次操作",409);
    }
}
