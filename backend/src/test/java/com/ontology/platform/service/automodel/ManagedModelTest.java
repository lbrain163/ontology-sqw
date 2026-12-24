package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.PublicSandbox;
import com.ontology.platform.service.AuditService;
import com.ontology.platform.service.OntologyService;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagedModelTest {
    private static final String SERVICE = "http://sqw-auto-model:18891";
    private final String token = UUID.randomUUID().toString().replace("-","").repeat(2);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final PublicSandbox sandbox = new PublicSandbox(true);
    private final ScopedClient client = new ScopedClient(SERVICE,token,true);
    private final ModelAccess access = new ModelAccess(request,sandbox,db,true,client);

    ManagedModelTest() {
        request.setAttribute("tenantId","default");
        request.setAttribute("userId","1");
        request.setAttribute("username","admin");
        request.setAttribute("roleCode","system");
        when(db.queryForObject(contains("BINARY username='admin'"),eq(Integer.class),eq("1"))).thenReturn(1);
    }

    @Test void onlyTheExplicitPrivateRouteWorksInsideTheSandbox() {
        assertThat(access.enabled()).isTrue();
        assertThatThrownBy(sandbox::requireCustomConnection).isInstanceOf(BusinessException.class);
        for (var invalid : List.of(new ScopedClient(SERVICE,token,false),
                new ScopedClient(SERVICE,"short",true),
                new ScopedClient(SERVICE + "/other",token,true),
                new ScopedClient("http://127.0.0.1:18891",token,false),
                new ScopedClient("http://127.0.0.1:18891",token,true))) {
            var disabled = new ModelAccess(request,sandbox,db,true,invalid);
            assertThat(disabled.enabled()).isFalse();
            assertThatThrownBy(disabled::requireAdmin).isInstanceOf(BusinessException.class);
        }
        assertThatThrownBy(new ModelAccess(request,sandbox,db,false,client)::requireAdmin)
                .isInstanceOf(BusinessException.class);
        assertThat(new ModelAccess(request,new PublicSandbox(false),db,true,client).enabled()).isFalse();
    }

    @Test void bothSignedIdentityAndCurrentAdminRowAreRequired() {
        for (var field : List.of("userId","tenantId","username","roleCode")) {
            var value = request.getAttribute(field);
            request.setAttribute(field,field.equals("userId") ? "2" : "demo");
            assertThat(access.enabled()).isFalse();
            assertThatThrownBy(access::requireAdmin).isInstanceOf(BusinessException.class);
            request.setAttribute(field,value);
        }
        when(db.queryForObject(contains("BINARY username='admin'"),eq(Integer.class),eq("1"))).thenReturn(0);
        assertThat(access.enabled()).isFalse();
    }

    @Test void historyAndYamlAreUnavailableEvenForTheManagedAdministrator() {
        var history = new ModelHistoryService(access,null,client,db);
        assertThatThrownBy(() -> history.existing(1)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> history.importFile(1,null)).isInstanceOf(BusinessException.class)
                .extracting("httpStatus").isEqualTo(403);
        assertThatThrownBy(() -> history.review("a".repeat(32))).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> client.get("/existing/energy")).isInstanceOf(BusinessException.class)
                .extracting("httpStatus").isEqualTo(404);
        assertThatThrownBy(() -> client.review(new byte[]{1})).isInstanceOf(BusinessException.class)
                .extracting("httpStatus").isEqualTo(404);
    }

    @Test void onlyEnergyIsListedEvenWhenThereAreLocalBindingsAndGrants() {
        var connector = mock(ScopedClient.class);
        when(connector.get("/catalog")).thenReturn(ModelData.parse("""
            {"models":{"chat":"DeepSeek-Flash","embed":"BAAI/bge-m3"},"sources":[
             {"bindingId":"energy","database":"bca_energy_basics","identity":"pin","available":true,
              "tables":[{"name":"test","tableId":"test","columns":[{"name":"id"}]}]}]}
            """));
        var service = new ModelSourceService(access,db,connector,"ignored local grants");
        when(db.queryForList(contains("FROM ont_auto_source"),eq("default"))).thenReturn(List.of(
                Map.of("id",1L,"binding_id","energy","generation",1L,"enabled",1,
                        "identity_pin",ModelData.hash(List.of("energy","bca_energy_basics","pin"))),
                Map.of("id",2L,"binding_id","pv"), Map.of("id",3L,"binding_id","jdbc")));
        var sources = service.list();
        assertThat(sources).hasSize(1);
        assertThat(sources.get(0)).containsEntry("available",true).containsEntry("bindingId","energy")
                .containsEntry("canReview",false).containsEntry("canImport",false);
        assertThatThrownBy(() -> service.tables(2)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.tables(3)).isInstanceOf(BusinessException.class);
        verify(db,never()).update(anyString(),any(Object[].class));
        verify(db,never()).queryForList(contains("ds_datasource"),any(Object[].class));
    }

    @Test void sharedAccountsCannotSeeJobIdsOrDraftNamesInAuditLogs() {
        var previous = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            request.setAttribute("username","demo");
            var audit = new AuditService(db);
            for (var role : List.of("demo_operator","system")) {
                request.setAttribute("roleCode",role);
                audit.list("","",20);
            }
            verify(db,times(2)).queryForList(contains("target NOT LIKE '/api/ontology/auto/%' AND action <> '确认建模草稿'"),eq(20));
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    @Test void versionListHidesUnpublishedAutoDraftsFromSharedAccounts() {
        var ontology = new OntologyService(db,null,null,null,access,null);
        ontology.versions();
        verify(db).queryForList(contains("d.version_id IS NULL OR v.status <> '草稿' OR ?"),eq(true));
        request.setAttribute("username","demo");
        ontology.versions();
        verify(db).queryForList(contains("d.version_id IS NULL OR v.status <> '草稿' OR ?"),eq(false));
    }
}
