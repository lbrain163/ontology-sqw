package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.OntologyService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelJobTest {
    final JdbcTemplate db = mock(JdbcTemplate.class);
    final ModelAccess access = mock(ModelAccess.class);
    final ModelScopeService scopes = mock(ModelScopeService.class);
    final ModelSourceService sources = mock(ModelSourceService.class);
    final ScopedClient client = mock(ScopedClient.class);
    final String id = "a".repeat(32);

    @Test void earlyPollDuringSubmissionDoesNotPermanentlyFail() {
        when(access.user()).thenReturn("1");
        when(access.tenant()).thenReturn("default");
        var jobs = new ModelJobService(db,access,scopes,client,new CandidateMatcher(),mock(OntologyService.class));
        when(db.queryForList(anyString(),eq(id),eq("default"),eq("1")))
            .thenReturn(List.of(Map.of("scope_json","{}","age_seconds",2)));
        when(client.get("/jobs/"+id)).thenThrow(ModelData.missing());
        assertEquals("queued",jobs.get(id,false).get("state"));
        verify(db,never()).update(contains("result_json="),any(),any(),any());
    }

    @Test void staleScopeOrExtraPayloadNeverStartsInference() {
        var jobs = new ModelJobService(db,access,scopes,client,new CandidateMatcher(), mock(OntologyService.class));
        when(scopes.confirmed(id)).thenThrow(ModelData.stale());
        var request = Map.<String,Object>of("scopeId",id,"requestId","test-1");
        var extra = new HashMap<>(request);
        extra.put("tables",List.of("secret"));
        assertThrows(BusinessException.class,()->jobs.start(extra));
        verifyNoInteractions(scopes);
        assertEquals(409,assertThrows(BusinessException.class,()->jobs.start(request)).getHttpStatus());
        assertThrows(BusinessException.class,()->jobs.get(id,false));
        verifyNoInteractions(client);
    }

    @Test void onlyOwnerAndIdenticalRequestCanReuseJobId() {
        when(access.user()).thenReturn("1");
        when(access.tenant()).thenReturn("default");
        var jobs = new ModelJobService(db,access,scopes,client,new CandidateMatcher(),mock(OntologyService.class));
        when(db.queryForList(anyString(),eq("default"),eq("1"),eq("test-1")))
            .thenReturn(List.of(Map.of("job_id",id,"scope_id",id,"state","queued")));
        assertEquals(id, jobs.start(Map.of("scopeId",id,"requestId","test-1")).get("jobId"));
        assertThrows(BusinessException.class,()->jobs.start(Map.of("scopeId","b".repeat(32),"requestId","test-1")));
        verifyNoInteractions(client,scopes);
    }

    @Test void rejectsWrongSourceAndInvalidYamlWithoutContactingModel() {
        var history = new ModelHistoryService(access,sources,client,db);
        when(sources.source(1,true)).thenReturn(new ModelSourceService.Source(1,"energy","db","energy",true,1,"rev","",List.of(),Map.of()));
        for (var file : List.of(new MockMultipartFile("file","bad.txt","text/plain",new byte[]{65}),
                new MockMultipartFile("file","bad.yml","text/plain",new byte[0]),
                new MockMultipartFile("file","bad.yaml","text/plain",new byte[2097153]),
                new MockMultipartFile("file","unbound.yaml","application/yaml",new byte[]{65}))) {
            assertThrows(BusinessException.class,()->history.importFile(1,file));
        }
        verifyNoInteractions(client);
    }
}
