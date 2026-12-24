package com.ontology.platform.service;

import com.ontology.platform.client.AiServiceClient;
import com.ontology.platform.client.MinioClientService;
import com.ontology.platform.client.TikaClient;
import com.ontology.platform.client.VectorJdbc;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import com.ontology.platform.config.AppProperties;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ManagedKnowledgeTest {
    private final PublicSandbox sandbox = new PublicSandbox(true);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final MinioClientService storage = mock(MinioClientService.class);
    private final TikaClient tika = mock(TikaClient.class);
    private final AiServiceClient ai = mock(AiServiceClient.class);
    private final VectorJdbc vectors = mock(VectorJdbc.class);
    private final MockHttpServletRequest request = new MockHttpServletRequest();
    private final KbService service = new KbService(db, storage, tika, ai, new AppProperties(),
            mock(AuditService.class), mock(ModelConfigService.class), sandbox, vectors);

    @BeforeEach
    void prepare() {
        assertFalse(sandbox.managedQa());
        ReflectionTestUtils.setField(sandbox, "qaManaged", true);
        // SHA-256("abc"), preceded by an unrelated entry and whitespace.
        ReflectionTestUtils.setField(sandbox, "sampleSha256",
                "other, BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD ");
        request.setAttribute("tenantId", "T");
        request.setAttribute("username", "demo");
        request.setAttribute("roleCode", "operator");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        when(db.queryForObject(contains("COUNT(*) FROM kb_space WHERE id"), eq(Integer.class), eq(4L), eq("T"))).thenReturn(1);
        when(db.update(any(PreparedStatementCreator.class), any(KeyHolder.class))).thenAnswer(invocation -> {
            invocation.<KeyHolder>getArgument(1).getKeyList().add(Map.of("id", 7L));
            return 1;
        });
        when(db.queryForList(contains("FROM kb_doc d"), eq("T"), eq(7L))).thenReturn(List.of(
                Map.of("space_id", 4L, "bucket", "docs", "object_key", "file", "name", "sample.txt")));
        when(tika.parse(any(), anyString())).thenReturn("公开示例");
        when(db.queryForList(contains("SELECT id, chunk_index"), eq(7L))).thenReturn(List.of(
                Map.of("id", 1L, "chunk_index", 0, "content", "公开示例")));
        when(ai.postJsonRaw(anyString(), any())).thenReturn(JsonUtil.mapper().createObjectNode().put("code", 0).put("count", 1));
    }

    @AfterEach
    void cleanup() {
        RequestContextHolder.resetRequestAttributes();
    }

    private void upload(String contents, boolean confirmed) {
        service.upload(4L, new MockMultipartFile("file", "sample.txt", "text/plain",
                contents.getBytes(StandardCharsets.UTF_8)), Map.of("managedApproved", String.valueOf(confirmed)));
    }

    @Test
    void onlyOriginalReviewedBytesCanBeAutoIndexedAndReindexed() {
        upload("abc", false);
        when(storage.getObjectBytes("docs", "file")).thenReturn(
                "abc".getBytes(StandardCharsets.UTF_8), "abc ".getBytes(StandardCharsets.UTF_8));
        service.reindex(7L, false);
        assertThrows(BusinessException.class, () -> service.reindex(7L, true));
        verify(ai, times(2)).postJsonRaw(eq("/api/ai/kb/index"), argThat(body ->
                Boolean.TRUE.equals(((Map<?, ?>) body).get("managed_approved"))));
    }

    @Test
    void explicitApprovalRequiresBothAdminAccountAndSystemRole() {
        upload("abc ", true);
        request.setAttribute("roleCode", "system");
        upload("abc ", true);
        request.setAttribute("username", "admin");
        upload("abc ", false);
        verifyNoInteractions(ai);
        upload("abc ", true);
        verify(ai).postJsonRaw(eq("/api/ai/kb/index"), argThat(body ->
                Boolean.TRUE.equals(((Map<?, ?>) body).get("managed_approved"))));
    }

    @Test
    void approvalCannotBeInjectedViaInternalRecall() {
        request.setRequestURI("/api/internal/kb/recall");
        service.recall(Map.of("query", "内部问题", "managed_approved", true));
        verify(ai).postJsonRaw(eq("/api/ai/recall"), argThat(payload ->
                !((Map<?, ?>) payload).containsKey("managed_approved")));
        request.setRequestURI("/api/kb/recall");
        service.recall(Map.of("query", "检索示例"));
        verify(ai).postJsonRaw(eq("/api/ai/recall"), argThat(payload ->
                Boolean.TRUE.equals(((Map<?, ?>) payload).get("managed_approved"))));
    }

    @Test
    void managedDefaultsAndEffectiveRecallParameters() {
        request.setRequestURI("/api/kb/recall");
        service.saveSpace(0, Map.of("name", "公开示例"));
        verify(db).update(contains("INSERT INTO kb_space"), eq("公开示例"), anyString(), anyString(),
                eq(5), eq(0.35), anyString(), anyString(), eq("T"));
        when(ai.postJsonRaw(eq("/api/ai/recall"), any())).thenReturn(JsonUtil.mapper().createObjectNode()
                .put("code", 0).put("top_k", 3).put("threshold", 0.42));
        Map<String, Object> result = service.recall(Map.of("query", "检索示例"));
        verify(ai).postJsonRaw(eq("/api/ai/recall"), argThat(payload ->
                Double.valueOf(0.35).equals(((Map<?, ?>) payload).get("threshold"))));
        assertEquals(3, result.get("topK"));
        assertEquals(0.42, result.get("threshold"));
    }

    @Test
    void vectorDeleteFailureStopsDocumentAndSpaceDeletion() {
        when(db.queryForObject(contains("COUNT(*) FROM kb_space WHERE tenant_id"), eq(Integer.class), eq("T"))).thenReturn(2);
        when(db.queryForList(contains("SELECT id FROM kb_doc WHERE space_id"), eq(Long.class), eq(4L), eq("T"))).thenReturn(List.of(7L));
        when(ai.postJsonRaw(eq("/api/ai/kb/delete"), any()))
                .thenReturn(JsonUtil.mapper().createObjectNode().put("code", 60006))
                .thenThrow(new IllegalStateException("timeout"));
        assertThrows(BusinessException.class, () -> service.deleteDoc(7L));
        assertThrows(BusinessException.class, () -> service.deleteSpace(4L));
        verifyNoInteractions(storage);
        verify(db, never()).update(contains("DELETE FROM kb_doc"), anyLong());
        verify(db, never()).update(contains("DELETE FROM kb_space"), anyLong(), anyString());
    }

    @Test
    void noIndexSuccessForEmptyMissingOrPartialCounts() {
        when(storage.getObjectBytes("docs", "file")).thenReturn("abc".getBytes(StandardCharsets.UTF_8));
        when(ai.postJsonRaw(eq("/api/ai/kb/index"), any())).thenReturn(
                JsonUtil.mapper().createObjectNode().put("code", 0).put("count", 0),
                JsonUtil.mapper().createObjectNode().put("code", 0),
                JsonUtil.mapper().createObjectNode().put("code", 0).put("count", 2));
        upload("abc", false);
        service.reindex(7L, false);
        service.reindex(7L, false);
        verify(db, times(3)).update(contains("SET status='索引失败'"), eq(1), anyString(), eq(7L));
        verify(db, never()).update(contains("SET status='已索引'"), anyInt(), anyLong());
        verify(ai, never()).postJsonRaw(eq("/api/ai/kb/delete"), any());
    }

    @Test
    void countsRealChunksAndDoesNotSynthesizeDemoContent() {
        when(vectors.countChunks("T")).thenReturn(8);
        when(db.queryForObject(contains("COUNT(*) FROM kb_chunk"), eq(Integer.class), eq("T"))).thenReturn(10);
        Map<String, Object> stats = service.stats();
        assertEquals(10, stats.get("chunks"));
        assertEquals(8, stats.get("vectorChunks"));
        assertEquals(true, stats.get("managedQa"));
        assertEquals(false, stats.get("canApproveManaged"));
        when(db.queryForList(contains("FROM kb_doc d"), eq("T"), eq(8L))).thenReturn(List.of(
                Map.of("description", "演示数据", "chunk_count", 99, "actual_chunks", 0)));
        assertEquals(0, service.getDoc(8L).get("chunks"));
        assertEquals(false, service.getDoc(8L).get("hasOriginal"));
        assertEquals(List.of(), service.preview(8L).get("chunks"));
        assertThrows(BusinessException.class, () -> service.reindex(8L, false));
    }

    @Test
    void selfHostedKeepsExistingIndexingWithoutCloudApproval() {
        ReflectionTestUtils.setField(sandbox, "qaManaged", false);
        upload("private", false);
        verify(ai).postJsonRaw(eq("/api/ai/kb/index"), argThat(body ->
                Boolean.FALSE.equals(((Map<?, ?>) body).get("managed_approved"))));
    }
}
