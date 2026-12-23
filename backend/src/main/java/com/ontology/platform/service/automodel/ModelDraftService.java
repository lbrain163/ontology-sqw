package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import com.ontology.platform.service.AuditService;
import com.ontology.platform.service.OntologyService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;
import static com.ontology.platform.service.automodel.ModelData.*;

@Service
public class ModelDraftService {
    private final JdbcTemplate db;
    private final ModelAccess access;
    private final OntologyService ontology;
    private final ChangeValidator validator;
    private final OntologyWriteGuard guard;
    private final AuditService audit;

    public ModelDraftService(JdbcTemplate db, ModelAccess access, OntologyService ontology,
                             ChangeValidator validator, OntologyWriteGuard guard, AuditService audit) {
        this.db = db;
        this.access = access;
        this.ontology = ontology;
        this.validator = validator;
        this.guard = guard;
        this.audit = audit;
    }

    @Transactional
    public Map<String,Object> create(Map<String,Object> job, Map<String,Object> body) {
        guard.ensureWritable();
        access.require();
        keys(body,"requestId","version","baseRevision","decisions");
        String version = str(body,"version"), request = str(body,"requestId"), jobId = validId(str(job,"jobId"));
        if (!version.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,31}"))
            throw new BusinessException(42010,"版本号需以字母或数字开头，可含点、横线及下划线，最多 32 位");
        check(request.matches("[a-zA-Z0-9_-]{1,80}"));
        var decisions = map(body.get("decisions"));
        String fingerprint = hash(List.of(jobId,body));
        var previous = db.queryForList("""
            SELECT version_id,request_hash FROM ont_auto_draft
            WHERE tenant_id=? AND user_id=? AND request_id=?
            """,access.tenant(),access.user(),request);
        if (!previous.isEmpty()) {
            var row = previous.get(0);
            if (!fingerprint.equals(row.get("request_hash"))) throw new BusinessException(42032,"本次提交内容已变化，请重新确认",409);
            return Map.of("versionId",row.get("version_id"),"changes",decisions);
        }
        var base = ontology.snapshot();
        String revision = hash(base);
        if (!revision.equals(job.get("baseRevision")) || !revision.equals(body.get("baseRevision")))
            throw new BusinessException(42032,"本体已变化，请重新匹配后确认",409);
        validator.validate(job,decisions,base);
        if (!db.queryForList("SELECT id FROM ont_version WHERE version=?",version).isEmpty())
            throw new BusinessException(42010,"版本号已存在：" + version);
        guard.ensureUniqueGraph(version,null);
        db.update("""
            INSERT INTO ont_version(version,status,note,operator,is_current,snapshot_json)
            VALUES (?,'草稿','数据源建模',?,0,NULL)
            """,version,ContextUtil.username());
        Long versionId = db.queryForObject("SELECT id FROM ont_version WHERE version=?",Long.class,version);
        db.update("""
            INSERT INTO ont_auto_draft(version_id,tenant_id,user_id,request_id,request_hash,job_id,task_json,base_json,decisions_json)
            VALUES (?,?,?,?,?,?,?,?,?)
            """,versionId,access.tenant(),access.user(),request,fingerprint,jobId,json(job),json(base),json(decisions));
        audit.log("确认建模草稿",version,"成功","等待发布");
        return Map.of("versionId",versionId,"changes",decisions);
    }

    public Map<String,Object> changes(long id) {
        access.requireAdmin();
        var row = db.queryForList("""
            SELECT d.*,v.status FROM ont_auto_draft d JOIN ont_version v ON d.version_id=v.id
            WHERE d.version_id=? AND d.tenant_id=?
            """,id,access.tenant()).stream().findFirst().orElseThrow(ModelData::missing);
        var scope = map(parse(str(row,"task_json")).get("scope"));
        var decisions = parse(str(row,"decisions_json"));
        var names = new HashMap<String,String>();
        for (var obj : rows(parse(str(row,"base_json")).get("objects"))) names.put(str(obj,"code"),str(obj,"name"));
        for (var obj : rows(decisions.get("objects"))) {
            if ("reuse".equals(obj.get("action"))) obj.put("targetName",names.get(obj.get("targetCode")));
        }
        return Map.of("versionId",id,"changes",decisions,"sourceName",str(scope,"sourceName"),
            "tables",rows(scope.get("tables")).stream().map(t -> str(t,"name")).toList(),
            "state",str(row,"status"),"jobId",str(row,"job_id"));
    }
}
