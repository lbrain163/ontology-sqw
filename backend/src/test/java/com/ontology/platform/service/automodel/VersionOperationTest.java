package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import java.util.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class VersionOperationTest {
    final JdbcTemplate db = mock(JdbcTemplate.class);
    final GraphService graph = mock(GraphService.class);
    final ModelAccess access = mock(ModelAccess.class);
    final OntologyService ontology = mock(OntologyService.class);
    final OntologyWriteGuard guard = mock(OntologyWriteGuard.class);
    final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
    final VersionOperationService service = new VersionOperationService(
        db,access,ontology,guard,new ChangeValidator(),graph,mock(AuditService.class),manager);

    VersionOperationTest() {
        when(manager.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
    }

    @Test void draftCannotBeRestoredAndAutoVersionsRequireAdmin() {
        when(db.queryForList(contains("FROM ont_version"),eq(1L))).thenReturn(List.of(Map.of("version","V1","status","草稿","tenant_id","default")));
        when(access.tenant()).thenReturn("default");
        assertThatThrownBy(() -> service.rollback(1)).isInstanceOf(BusinessException.class);
        verify(access).requireAdmin();
        verify(db,never()).update(anyString(),any(Object[].class));
        verifyNoInteractions(graph);
    }

    @Test void malformedSnapshotNeverSchedulesAnOperation() {
        when(db.queryForList(contains("FROM ont_version"),eq(1L))).thenReturn(List.of(Map.of("version","V1","status","已发布","snapshot_json","{}")));
        assertThatThrownBy(() -> service.rollback(1)).isInstanceOf(BusinessException.class);
        verify(db,never()).update(anyString(),any(Object[].class));
        verifyNoInteractions(graph);
    }

    @Test void pendingOperationBlocksEveryOtherWriter() {
        var real = new OntologyWriteGuard(db);
        when(db.queryForList(contains("FROM ont_auto_operation"))).thenReturn(List.of(Map.of("version_id",2L)));
        assertThatThrownBy(real::ensureWritable).isInstanceOf(BusinessException.class);
        verify(db).queryForObject(contains("FOR UPDATE"),eq(Integer.class));
    }

    private Map<String,Object> base() {
        return ModelData.parse("""
            {"objects":[{"code":"Site","name":"点位","term":"","source":"本体建模","description":"",
             "parent":"物理对象","status":"已发布","attributes":[]}],"relations":[],"rules":[],"terms":[],"dtypes":[],"enums":[]}
            """);
    }

    @Test void failedReadbackRollsBackAndOnlyTheSameOperationCanResume() {
        var snapshot = base();
        String revision = ModelData.hash(snapshot);
        when(ontology.snapshot()).thenReturn(snapshot);
        when(ontology.versions()).thenReturn(List.of(Map.of("id",1L,"status","已发布")));
        when(db.queryForList(contains("FROM ont_version"),eq(1L))).thenReturn(List.of(Map.of("version","V2","status","草稿")));
        var intent = new HashMap<String,Object>();
        when(guard.lock()).thenAnswer(call -> intent.isEmpty() ? Optional.empty() : Optional.of(intent));
        when(db.update(contains("INSERT INTO ont_auto_operation"),anyString(),eq(1L),eq("publish"),eq(revision),eq(revision)))
            .thenAnswer(call -> {
                intent.putAll(Map.of("operation_id",call.getArgument(1),"version_id",1L,"operation_type","publish",
                    "base_revision",revision,"target_revision",revision));
                return 1;
            });
        when(db.update(startsWith("UPDATE ont_auto_operation"),anyString())).thenReturn(1);
        when(db.update(contains("UPDATE ont_version SET is_current=1"),any(Object[].class))).thenReturn(1);
        doThrow(new BusinessException(50010,"读取失败")).doNothing().when(graph).publishSchema("V2",snapshot);
        assertThatThrownBy(() -> service.publish(1)).isInstanceOf(BusinessException.class).hasMessageContaining("恢复");
        verify(manager).rollback(any());
        verify(db,never()).update(startsWith("UPDATE ont_version"),any(Object[].class));
        assertThatThrownBy(() -> service.rollback(1)).isInstanceOf(BusinessException.class).hasMessageContaining("上次操作");
        assertThat(service.publish(1)).containsEntry("status","已发布");
        verify(db,times(1)).update(contains("INSERT INTO ont_auto_operation"),any(Object[].class));
        verify(db,times(1)).update(startsWith("UPDATE ont_auto_operation"),anyString());
        verify(graph,times(2)).publishSchema("V2",snapshot);
    }

    @Test void changedDefinitionListsTheObjectAndPreservesDraft() {
        var saved = base();
        var current = base();
        ModelData.rows(current.get("objects")).get(0).put("description","新定义");
        when(access.tenant()).thenReturn("default");
        when(ontology.snapshot()).thenReturn(current);
        when(db.queryForList(contains("FROM ont_version"),eq(1L))).thenReturn(List.of(Map.of(
            "version","V2","status","草稿","tenant_id","default","base_json", ModelData.json(saved),
            "task_json",ModelData.json(Map.of("baseRevision",ModelData.hash(saved))))));
        assertThatThrownBy(() -> service.publish(1)).isInstanceOf(BusinessException.class).hasMessageContaining("点位");
        verify(access).require();
        verify(db,never()).update(anyString(),any(Object[].class));
        verifyNoInteractions(graph);
    }

    @Test void legacyAiApplyAndBootstrapShareTheWriteGuard() {
        var live = new OntologyService(db,graph,null,mock(AuditService.class),access,guard);
        doThrow(OntologyWriteGuard.pending()).when(guard).ensureWritable();
        assertThatThrownBy(() -> live.applyAiSuggestions(Map.of())).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> live.saveObject(Map.of())).hasMessageContaining("上次操作");
        assertThatThrownBy(live::initializePublishedSchema).isInstanceOf(BusinessException.class);
        verifyNoInteractions(db,graph);
    }

    @Test void legacyAndAutoVersionNamesCannotAliasAnArchivedGraph() {
        var real = new OntologyWriteGuard(db);
        when(db.queryForList(contains("FROM ont_version"))).thenReturn(List.of(Map.of("id",8L,"version","V1 归档")));
        assertThatThrownBy(() -> real.ensureUniqueGraph("V1___",null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> real.ensureUniqueGraph("V1___",7L)).isInstanceOf(BusinessException.class);
        assertThatCode(() -> real.ensureUniqueGraph("V1 归档",8L)).doesNotThrowAnyException();
        assertThatCode(() -> real.ensureUniqueGraph("V1.6",null)).doesNotThrowAnyException();
    }

    @Test void oldEditorAlsoChecksTheNormalizedArchiveName() {
        var live = new OntologyService(db,graph,null,mock(AuditService.class),access,guard);
        doThrow(new BusinessException(42010,"图名冲突")).when(guard).ensureUniqueGraph("V1-test",null);
        assertThatThrownBy(() -> live.createVersion(Map.of("version","V1-test"))).hasMessageContaining("图名");
        verify(db,never()).update(anyString(),any(Object[].class));
    }

    @Test void historicalReleasesAndArchivesAreNeverRepublishedAsNewSnapshots() {
        for (String state : List.of("已归档","已发布")) {
            when(db.queryForList(contains("FROM ont_version"),eq(1L))).thenReturn(List.of(
                Map.of("id",1L,"version","V1","status",state,"is_current",0,"snapshot_json",ModelData.json(base()))));
            assertThatThrownBy(() -> service.publish(1)).isInstanceOf(BusinessException.class).hasMessageContaining("历史版本");
        }
        verify(db,never()).update(anyString(),any(Object[].class));
        verifyNoInteractions(graph);
    }

    @Test void legacyBatchDefersOneSnapshotUntilCommitAndSkipsItIfPublicationIsPending() {
        var live = new OntologyService(db,graph,null,mock(AuditService.class),access,new OntologyWriteGuard(db));
        var body = Map.<String,Object>of("rules",List.of(Map.of("name","first"),Map.of("name","second")));
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThat(live.applyAiSuggestions(body)).containsEntry("rulesAdded",2);
            verifyNoInteractions(graph);
            assertThat(TransactionSynchronizationManager.getSynchronizations()).hasSize(1);
            TransactionSynchronizationUtils.triggerAfterCommit();
            verify(graph,times(1)).syncSchema(anyMap());
            when(db.queryForList(contains("FROM ont_auto_operation"))).thenReturn(List.of(Map.of("version_id",1L)));
            TransactionSynchronizationUtils.triggerAfterCommit();
            verify(graph,times(1)).syncSchema(anyMap());
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
    }

    @Test void rollbackOfLaterBatchWriteNeverLeaksEarlierEditsToGraph() {
        var live = new OntologyService(db,graph,null,mock(AuditService.class),access,new OntologyWriteGuard(db));
        when(db.update(startsWith("INSERT INTO ont_rule"),any(Object[].class))).thenReturn(1).thenThrow(new IllegalStateException());
        var body = Map.<String,Object>of("rules",List.of(Map.of("name","first"),Map.of("name","second")));
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThatThrownBy(() -> live.applyAiSuggestions(body)).isInstanceOf(IllegalStateException.class);
            TransactionSynchronizationUtils.triggerAfterCompletion(1);
            verifyNoInteractions(graph);
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
    }
}
