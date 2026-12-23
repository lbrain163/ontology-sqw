package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.AuditService;
import com.ontology.platform.service.OntologyService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelDraftServiceTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final ModelAccess access = mock(ModelAccess.class);
    private final OntologyService ontology = mock(OntologyService.class);
    private final OntologyWriteGuard guard = mock(OntologyWriteGuard.class);
    private final ModelDraftService drafts = new ModelDraftService(db,access,ontology,
        new ChangeValidator(),guard,mock(AuditService.class));
    private final Map<String,Object> snapshot = Map.of("objects",List.of(),"relations",List.of());
    private final Map<String,Object> decisions = Map.of("objects",List.of(
        Map.of("candidateId","m","action","create","code","Meter","name","电表")),
        "attributes",List.of(),"relations",List.of());
    private final Map<String,Object> body = Map.of("version","V2.1","requestId","test-request",
        "baseRevision",ModelData.hash(snapshot),"decisions",decisions);
    private final Map<String,Object> job = Map.of("jobId","a".repeat(32),"baseRevision",ModelData.hash(snapshot),"state","ready",
        "scope",Map.of("tables",List.of(Map.of("name","meter","columns",List.of(Map.of("name","kw"))))),
        "candidates",Map.of("objects",List.of(Map.of("candidateId","m","table","meter","code","Meter","name","电表",
            "evidence","meter.kw")),"attributes",List.of(),"relations",List.of()));

    @Test
    void duplicateRequestReturnsSameDraftButChangedPayloadIsRejected() {
        when(access.tenant()).thenReturn("default");
        when(access.user()).thenReturn("1");
        when(ontology.snapshot()).thenReturn(snapshot);
        when(db.queryForObject(contains("SELECT id FROM ont_version"),eq(Long.class),eq("V2.1"))).thenReturn(42L);
        var created = drafts.create(job,body);
        verify(guard).ensureUniqueGraph("V2.1",null);
        assertThat(created).containsEntry("versionId",42L).containsEntry("changes",decisions);
        verify(db).update(contains("INSERT INTO ont_version"),any(Object[].class));
        verify(db).update(contains("INSERT INTO ont_auto_draft"),any(Object[].class));
        verify(db,never()).update(matches(".*(ont_attribute|ont_object_type|ont_relation).*"),any(Object[].class));
        when(db.queryForList(contains("FROM ont_auto_draft"),eq("default"),eq("1"),eq("test-request")))
            .thenReturn(List.of(Map.of("version_id",42L,"request_hash",ModelData.hash(List.of(job.get("jobId"),body)))));
        assertThat(drafts.create(job,body)).isEqualTo(created);
        var modified = new HashMap<>(body);
        modified.put("version","V3");
        assertThatThrownBy(() -> drafts.create(job,modified)).isInstanceOf(BusinessException.class);
        verify(ontology,times(1)).snapshot();
    }

    @Test
    void staleRevisionAndInvalidVersionFailBeforeAnyWrite() {
        when(ontology.snapshot()).thenReturn(Map.of("objects",List.of(Map.of("code","Changed"))));
        assertThatThrownBy(() -> drafts.create(job,body)).isInstanceOf(BusinessException.class);
        var modified = new HashMap<>(body);
        modified.put("version","!bad version");
        assertThatThrownBy(() -> drafts.create(job,modified)).isInstanceOf(BusinessException.class);
        verify(db,never()).update(anyString(),any(Object[].class));
    }
}
