package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.service.AuditService;
import com.ontology.platform.service.GraphService;
import com.ontology.platform.service.OntologyService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDate;
import java.util.*;
import static com.ontology.platform.service.automodel.ModelData.*;

/**
 * A committed intent fences the shared SQL definitions and named graphs. The second
 * transaction changes SQL only if Fuseki confirms both graphs. An interrupted request
 * leaves the intent pending. Repeating that endpoint replays the same replacement.
 */
@Service
public class VersionOperationService {
    private static final Logger log = LoggerFactory.getLogger(VersionOperationService.class);
    private final JdbcTemplate db;
    private final ModelAccess access;
    private final OntologyService ontology;
    private final OntologyWriteGuard guard;
    private final ChangeValidator validator;
    private final GraphService graph;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final SnapshotWriter writer;

    public VersionOperationService(JdbcTemplate db, ModelAccess access, OntologyService ontology,
            OntologyWriteGuard guard, ChangeValidator validator, GraphService graph, AuditService audit,
            PlatformTransactionManager manager) {
        this.db = db;
        this.access = access;
        this.ontology = ontology;
        this.guard = guard;
        this.validator = validator;
        this.graph = graph;
        this.audit = audit;
        this.tx = new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.writer = new SnapshotWriter(db);
    }

    public Map<String,Object> publish(long id) { return run(id,false); }
    public Map<String,Object> rollback(long id) { return run(id,true); }

    private record Operation(String key, long id, String version, boolean rollback, boolean auto,
                             String baseRevision, Map<String,Object> target) {}

    private Map<String,Object> run(long id, boolean rollback) {
        var op = tx.execute(status -> prepare(id,rollback));
        if (op != null) {
            try {
                tx.executeWithoutResult(status -> finish(op));
            } catch (RuntimeException ex) {
                log.warn("版本同步待核对，版本 ID {}，操作 {}，异常 {}",id,op.key,ex.getClass().getSimpleName());
                throw new BusinessException(42033,"版本同步未确认，请刷新版本管理并恢复上次操作",503);
            }
        }
        return ontology.versions().stream().filter(v -> number(v,"id")==id).findFirst().orElseThrow(ModelData::missing);
    }

    private Operation prepare(long versionId, boolean rollback) {
        var pending = guard.lock();
        String action = rollback ? "rollback" : "publish";
        var v = db.queryForList("""
            SELECT v.*,d.tenant_id,d.task_json,d.base_json,d.decisions_json FROM ont_version v
            LEFT JOIN ont_auto_draft d ON d.version_id=v.id WHERE v.id=?
            """,versionId).stream().findFirst().orElseThrow(() -> new BusinessException(42011,"版本不存在"));
        String version = str(v,"version");
        boolean auto = v.get("tenant_id") != null;
        if (auto) {
            if (rollback || pending.isPresent()) access.requireAdmin();
            else access.require();
            if (!v.get("tenant_id").equals(access.tenant())) throw missing();
        }
        if (pending.isPresent() && (number(pending.get(),"version_id") != versionId ||
                !action.equals(pending.get().get("operation_type")))) throw OntologyWriteGuard.pending();
        if (rollback && (!Set.of("已发布","已归档").contains(str(v,"status")) || v.get("snapshot_json")==null))
            throw new BusinessException(42011,"草稿或无快照的版本不可回滚");
        guard.ensureUniqueGraph(version,versionId);
        boolean draft = "草稿".equals(v.get("status")) && v.get("snapshot_json") == null && !JsonUtil.bool(v,"is_current",false);
        if (!rollback && !auto && !draft)
            throw new BusinessException(42011,"历史版本不可重新发布，请创建新草稿或使用回滚");
        var base = ontology.snapshot();
        String revision = hash(base);
        Map<String,Object> target = base;
        if (rollback) {
            target = SnapshotValidator.read(str(v,"snapshot_json"));
        } else if (auto) {
            if (!draft) {
                if (pending.isEmpty() && "已发布".equals(v.get("status")) && JsonUtil.bool(v,"is_current",false)
                        && revision.equals(hash(SnapshotValidator.read(str(v,"snapshot_json"))))) return null;
                throw new BusinessException(42011,"此版本已发布，恢复该版本请使用回滚");
            }
            var job = parse(str(v,"task_json"));
            var saved = parse(str(v,"base_json"));
            if (!revision.equals(job.get("baseRevision")) || !revision.equals(hash(saved))) throw conflict(saved,base);
            var decisions = parse(str(v,"decisions_json"));
            target = SnapshotWriter.merge(base,validator.validate(job,decisions,base));
        }
        SnapshotValidator.validate(target);
        String targetRevision = hash(target);
        String key;
        if (pending.isPresent()) {
            var op = pending.get();
            if (!revision.equals(op.get("base_revision")) || !targetRevision.equals(op.get("target_revision")))
                throw new BusinessException(42032,"待恢复版本的基准或目标已变化，请核对版本记录",409);
            key = str(op,"operation_id");
        } else {
            key = id();
            db.update("""
                INSERT INTO ont_auto_operation(operation_id,version_id,operation_type,base_revision,target_revision,state)
                VALUES(?,?,?,?,?,'pending')
                """,key,versionId,action,revision,targetRevision);
        }
        return new Operation(key,versionId,version,rollback,auto,revision,target);
    }

    private void finish(Operation op) {
        var pending = guard.lock();
        if (pending.isEmpty() || !op.key.equals(pending.get().get("operation_id"))) {
            // A concurrent retry may already have verified and committed this exact operation.
            if ("done".equals(db.queryForObject("SELECT state FROM ont_auto_operation WHERE operation_id=?",String.class,op.key))) return;
            throw OntologyWriteGuard.pending();
        }
        var base = ontology.snapshot();
        check(op.baseRevision.equals(hash(base)));
        if (op.rollback) writer.restore(op.target);
        else if (op.auto) writer.append(base,op.target);
        check(hash(ontology.snapshot()).equals(hash(op.target)));
        graph.publishSchema(op.version,op.target);
        db.update("UPDATE ont_version SET is_current=0 WHERE is_current=1");
        if (op.rollback) {
            check(db.update("UPDATE ont_version SET is_current=1,status='已发布' WHERE id=?",op.id)==1);
        } else {
            check(db.update("""
                UPDATE ont_version SET is_current=1,status='已发布',release_date=?,operator=?,snapshot_json=? WHERE id=?
                """,LocalDate.now().toString(),ContextUtil.username(),json(op.target),op.id)==1);
        }
        check(db.update("UPDATE ont_auto_operation SET state='done' WHERE operation_id=? AND state='pending'",op.key)==1);
        audit.log(op.rollback ? "回滚本体版本" : "发布本体版本",op.version,"成功","已核对生效图及版本图");
    }

    private static BusinessException conflict(Map<String,Object> saved, Map<String,Object> live) {
        var labels = Map.of("objects","对象","relations","关系","rules","规则","dtypes","类型","terms","术语","enums","枚举");
        var changes = new LinkedHashSet<String>();
        for (var section : labels.keySet()) {
            var before = rows(saved.get(section));
            var after = rows(live.get(section));
            if (before.equals(after)) continue;
            for (var row : before) if (!after.contains(row)) changes.add(labels.get(section) + "“" + row.get("name") + "”");
            for (var row : after) if (!before.contains(row)) changes.add(labels.get(section) + "“" + row.get("name") + "”");
            if (changes.isEmpty()) changes.add(labels.get(section));
        }
        return new BusinessException(42032,"本体已变化，请重新匹配并审核：" + String.join("、",changes.stream().limit(8).toList()),409);
    }
}
