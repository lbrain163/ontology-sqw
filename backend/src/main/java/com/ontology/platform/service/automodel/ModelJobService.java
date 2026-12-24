package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.OntologyService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import java.util.*;

import static com.ontology.platform.service.automodel.ModelData.*;

/** Persist the request first. Never infer the current task from a global "latest" file. */
@Service
public class ModelJobService {
    private final JdbcTemplate db;
    private final ModelAccess access;
    private final ModelScopeService scopes;
    private final ScopedClient client;
    private final CandidateMatcher matcher;
    private final OntologyService ontology;

    public ModelJobService(JdbcTemplate db, ModelAccess access, ModelScopeService scopes, ScopedClient client,
                           CandidateMatcher matcher, OntologyService ontology) {
        this.db = db;
        this.access = access;
        this.scopes = scopes;
        this.client = client;
        this.matcher = matcher;
        this.ontology = ontology;
    }

    private Optional<Map<String,Object>> existing(String requestId,String scopeId) {
        return db.queryForList("""
                SELECT job_id,scope_id,state FROM ont_auto_job
                WHERE tenant_id=? AND user_id=? AND request_id=?
                """,access.tenant(),access.user(),requestId).stream().findFirst().map(row->{
            if (!scopeId.equals(row.get("scope_id"))) throw stale();
            return Map.of("jobId",row.get("job_id"),"state",row.get("state"));
        });
    }

    public Map<String,Object> start(Map<String,Object> body) {
        access.require();
        keys(body,"scopeId","requestId");
        String scopeId = validId(str(body,"scopeId")), requestId = str(body,"requestId");
        check(requestId.matches("[a-zA-Z0-9_-]{1,80}"));
        var prior = existing(requestId,scopeId);
        if (prior.isPresent()) return prior.get();
        var scope = scopes.confirmed(scopeId);
        var tables = ModelScopeService.payload(rows(scope.get("tables")));
        String jobId = id();
        try {
            int inserted = db.update("""
                    INSERT INTO ont_auto_job(job_id,tenant_id,user_id,request_id,scope_id,state)
                    SELECT ?,s.tenant_id,s.user_id,?,s.scope_id,'queued'
                    FROM ont_auto_scope s JOIN ont_auto_source a ON a.id=s.source_id AND a.tenant_id=s.tenant_id
                    WHERE s.scope_id=? AND s.user_id=? AND s.tenant_id=? AND s.expires_at>CURRENT_TIMESTAMP
                    AND a.enabled=1 AND a.generation=?
                    """,jobId,requestId,scopeId,access.user(),access.tenant(),number(scope,"generation"));
            if (inserted != 1) throw stale();
        } catch (DuplicateKeyException repeat) {
            return existing(requestId,scopeId).orElseThrow(ModelData::stale);
        }
        try {
            var receipt = client.start(Map.of("jobId",jobId,"tables",tables));
            check(jobId.equals(receipt.get("jobId")));
        } catch (BusinessException e) {
            // A lost acknowledgement may still mean the coordinator accepted this job.
            // The browser will poll its original ID. Never resubmit on a timeout.
            if (e.getHttpStatus() < 500) {
                finish(jobId,failure("本次请求未被接受，请重新核对建模范围"),false);
                throw e;
            }
        }
        return Map.of("jobId",jobId,"state","queued");
    }

    private Map<String,Object> failure(String message) {
        return Map.of("state","failed","stage",message,"warnings",List.of(message));
    }

    private void finish(String jobId,Map<String,Object> result,boolean rematch) {
        db.update("UPDATE ont_auto_job SET result_json=?,state=? WHERE job_id=?"
                +(rematch ? "" : " AND result_json IS NULL"),json(result),str(result,"state"),jobId);
    }

    private Map<String,Object> progress(String id,long elapsed) {
        try {
            var result = client.get("/jobs/"+validId(id));
            check(id.equals(result.get("jobId")));
            return result;
        } catch (BusinessException e) {
            if (e.getHttpStatus()==404) {
                // Another tab may have seen the DB receipt before the coordinator accepted the POST.
                if (elapsed < 30) return Map.of("state","queued","stage","正在提交建模范围");
                return failure("建模服务未确认收到本次任务，请重新提交");
            }
            throw e;
        }
    }

    public Map<String,Object> get(String jobId,boolean rematch) {
        access.require();
        var row = db.queryForList("""
                SELECT j.result_json,s.scope_json,TIMESTAMPDIFF(SECOND,j.created_at,NOW()) AS age_seconds FROM ont_auto_job j
                JOIN ont_auto_scope s ON s.scope_id=j.scope_id AND s.tenant_id=j.tenant_id AND s.user_id=j.user_id
                WHERE j.job_id=? AND j.tenant_id=? AND j.user_id=?
                """,validId(jobId),access.tenant(),access.user()).stream().findFirst().orElseThrow(ModelData::missing);
        var scope = parse(str(row,"scope_json"));
        boolean stored = row.get("result_json") != null;
        var data = stored ? parse(str(row,"result_json")) : progress(jobId,number(row,"age_seconds"));
        String state = str(data,"state");
        check(Set.of("queued","running","failed","partial","ready").contains(state));
        boolean ready = state.equals("ready") || state.equals("partial");
        if (rematch && !ready) throw stale();
        if (rematch || (!stored && ready)) scopes.verify(scope);
        var result = new LinkedHashMap<String,Object>();
        result.put("state",state);
        result.put("stage",data.getOrDefault("stage","等待分析"));
        result.put("warnings",data.getOrDefault("warnings",List.of()));
        if (ready) {
            Map<String,Object> candidates;
            try {
                candidates = map(data.get("candidates"));
                ModelScopeService.checkReferences(rows(scope.get("tables")),candidates);
            } catch (BusinessException invalidResult) {
                var failed = new LinkedHashMap<>(failure("候选来源与确认的结构不符，请重新建模"));
                if (!stored) finish(jobId,failed,false);
                failed.put("jobId",jobId);
                failed.put("scope",scope);
                return failed;
            }
            if (!stored || rematch) {
                var snapshot = ontology.snapshot();
                result.put("candidates",matcher.match(candidates,snapshot));
                result.put("baseRevision",matcher.revision(snapshot));
            } else {
                result.put("candidates",candidates);
                result.put("baseRevision",str(data,"baseRevision"));
            }
        }
        if ((!stored || rematch) && (ready || state.equals("failed"))) finish(jobId,result,rematch);
        result.put("scope",scope);
        result.put("jobId",jobId);
        return result;
    }

    public Map<String,Object> forDraft(String jobId) {
        var job = get(jobId,false);
        if (!Set.of("ready","partial").contains(str(job,"state"))) throw stale();
        scopes.verify(map(job.get("scope")));
        return job;
    }
}
