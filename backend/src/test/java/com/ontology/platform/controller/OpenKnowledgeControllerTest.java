package com.ontology.platform.controller;

import com.ontology.platform.client.MinioClientService;
import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.AppProperties;
import com.ontology.platform.config.PublicSandbox;
import com.ontology.platform.service.AuditService;
import com.ontology.platform.service.OpenApiKeyService;
import com.ontology.platform.service.OpenKnowledgeService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCreator;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OpenKnowledgeControllerTest {
    private static final String ROOT = "/open/v1/knowledge";
    private static final String CLIENT = "a".repeat(64);
    private static final String OTHER = "b".repeat(64);
    private static final String KEY = "x".repeat(40);
    private static final byte[] CONTENT = "abc".getBytes(UTF_8);
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final MinioClientService storage = mock(MinioClientService.class);
    private final PublicSandbox sandbox = new PublicSandbox(true);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        var auth = new OpenApiKeyService(db, mock(AuditService.class), KEY);
        var service = new OpenKnowledgeService(db, storage, sandbox, new AppProperties());
        mvc = MockMvcBuilders.standaloneSetup(new OpenKnowledgeController(auth, service))
                .defaultRequest(get("/").header("Authorization", "Bearer " + KEY)
                        .header("X-Energy-Client", CLIENT)).build();
    }

    @Test
    void requiresPortalKeyAndTrustedClientOnEveryOperation() throws Exception {
        for (var request : List.of(get(ROOT + "/spaces"), get(ROOT + "/files"),
                multipart(ROOT + "/files").file("file", CONTENT).param("spaceId", "1"),
                get(ROOT + "/files/u7/download"), delete(ROOT + "/files/u7"))) {
            mvc.perform(request.header("X-Energy-Client", "invalid")).andExpect(status().isBadRequest());
        }
        mvc.perform(get(ROOT + "/files").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
        verify(db).queryForList(contains("FROM app_api_key"), anyString());
        verifyNoMoreInteractions(db);
        verifyNoInteractions(storage);
    }

    @Test
    void approvedBytesAndPublishedMetadataOnlyAndNoStorageOrUserFields() throws Exception {
        ReflectionTestUtils.setField(sandbox, "qaManaged", true);
        ReflectionTestUtils.setField(sandbox, "sampleSha256",
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        Map<String, Object> sample = Map.of("id", 1L, "space_id", 4L, "name", "sample.txt",
                "bucket", "ontology-docs", "object_key", "space-4/file", "size_bytes", 3L,
                "status", "已索引", "snippet", "abc", "owner", "private", "error_msg", "sensitive");
        Map<String, Object> published = Map.of("id", 2L, "space_id", 4L, "name", "公开目录.pdf",
                "status", "已发布", "description", "目录摘要");
        when(db.queryForList(contains("FROM kb_doc d JOIN kb_space"), any(Object[].class)))
                .thenReturn(List.of(sample, published));
        when(storage.getObjectBytes("ontology-docs", "space-4/file")).thenReturn(CONTENT, CONTENT, "xyz".getBytes(UTF_8));
        mvc.perform(get(ROOT + "/files").param("spaceId", "4"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].canAsk").value(true))
                .andExpect(jsonPath("$.data[0].hasOriginal").value(true))
                .andExpect(jsonPath("$.data[0].canDelete").value(false))
                .andExpect(jsonPath("$.data[1].hasOriginal").value(false))
                .andExpect(jsonPath("$.data[1].snippet").value("目录摘要"))
                .andExpect(content().string(not(containsString("space-4/file"))))
                .andExpect(content().string(not(containsString("ontology-docs"))))
                .andExpect(content().string(not(containsString("private"))))
                .andExpect(content().string(not(containsString("sensitive"))));
        mvc.perform(get(ROOT + "/files/1/download")).andExpect(status().isOk()).andExpect(content().bytes(CONTENT));
        mvc.perform(get(ROOT + "/files/1/download")).andExpect(status().isNotFound());
        mvc.perform(get(ROOT + "/files")).andExpect(jsonPath("$.data.length()").value(1));
        mvc.perform(delete(ROOT + "/files/1")).andExpect(status().isForbidden());
    }

    @Test
    void spaceCountsExcludeHiddenDocumentsAndUnreviewedIndexes() throws Exception {
        when(db.queryForList(contains("FROM kb_doc"), any(Object[].class))).thenReturn(List.of(
                Map.of("id", 1L, "space_id", 4L, "name", "sample.txt", "bucket", "ontology-docs",
                        "object_key", "space-4/file", "size_bytes", 3L, "status", "已索引"),
                Map.of("id", 2L, "space_id", 4L, "status", "已发布"),
                Map.of("id", 3L, "space_id", 5L, "status", "待复核")));
        when(db.queryForList(contains("FROM kb_space WHERE tenant_id=?"), eq("default"))).thenReturn(List.of(
                Map.of("id", 4L, "name", "设备资料"), Map.of("id", 5L, "name", "内部资料")));
        mvc.perform(get(ROOT + "/spaces")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].docsCount").value(1))
                .andExpect(jsonPath("$.data[0].name").value("设备资料"));
        mvc.perform(get(ROOT + "/files/1/download")).andExpect(status().isNotFound());
        verifyNoInteractions(storage);
    }

    @Test
    void uploadUsesOnlyPrivateStorageAndIgnoresApprovalOrClientOverrides() throws Exception {
        when(db.queryForList(contains("FROM kb_doc"), any(Object[].class)))
                .thenReturn(List.of(Map.of("id", 1L, "space_id", 4L, "status", "已发布")));
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(contains("INSERT INTO energy_knowledge_upload"), eq(Statement.RETURN_GENERATED_KEYS)))
                .thenReturn(statement);
        when(db.update(any(PreparedStatementCreator.class), any(KeyHolder.class))).thenAnswer(invocation -> {
            invocation.<PreparedStatementCreator>getArgument(0).createPreparedStatement(connection);
            invocation.<KeyHolder>getArgument(1).getKeyList().add(Map.of("id", 7L));
            return 1;
        });
        when(db.queryForMap(contains("tenant_id=? AND client_id=?"), eq("default"), eq(CLIENT), eq(7L)))
                .thenReturn(Map.of("id", 7L, "name", "测试.txt", "space_id", 4L, "snippet", "abc"));
        mvc.perform(multipart(ROOT + "/files").file(new MockMultipartFile("file", "测试.txt", "text/plain", CONTENT))
                        .param("spaceId", "4").param("clientId", OTHER).param("managedApproved", "true"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value("u7"))
                .andExpect(jsonPath("$.data.canAsk").value(false))
                .andExpect(jsonPath("$.data.canDelete").value(true))
                .andExpect(jsonPath("$.data.status").value("待复核"))
                .andExpect(jsonPath("$.data.snippet").value("abc"));
        verify(statement).setString(2, CLIENT);
        verify(statement).setBytes(7, CONTENT);
        verifyNoInteractions(storage);
    }

    @Test
    void privateReadAndDeleteRequireMatchingClientAndTenant() throws Exception {
        when(db.queryForList(contains("tenant_id=? AND client_id=? AND id=?"), eq("default"), eq(CLIENT), eq(7L)))
                .thenReturn(List.of(Map.of("name", "测试.txt", "content", CONTENT)));
        when(db.update(contains("tenant_id=? AND client_id=? AND id=?"), eq("default"), eq(CLIENT), eq(7L)))
                .thenReturn(1);
        mvc.perform(get(ROOT + "/files/u7/download").header("X-Energy-Client", OTHER)
                        .accept(MediaType.APPLICATION_OCTET_STREAM))
                .andExpect(status().isNotFound()).andExpect(content().contentType(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(44010));
        mvc.perform(delete(ROOT + "/files/u7").header("X-Energy-Client", OTHER))
                .andExpect(status().isNotFound());
        mvc.perform(get(ROOT + "/files/u7/download"))
                .andExpect(status().isOk()).andExpect(content().bytes(CONTENT))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Disposition", containsString("attachment")));
        mvc.perform(delete(ROOT + "/files/u7")).andExpect(status().isOk());
        verifyNoInteractions(storage);
    }

    @Test
    void badNamesFileSignaturesAndLargeFilesAreRejectedBeforePersistence() throws Exception {
        for (String name : List.of("../file.txt", "bad\r\n.txt", "bad.exe", "bad.docx", "bad.pdf")) {
            mvc.perform(multipart(ROOT + "/files")
                            .file(new MockMultipartFile("file", name, "text/plain", CONTENT)).param("spaceId", "1"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(multipart(ROOT + "/files")
                        .file(new MockMultipartFile("file", "large.csv", "text/csv", new byte[5242881])).param("spaceId", "1"))
                .andExpect(status().isPayloadTooLarge());
        verifyNoInteractions(db, storage);
    }

    @Test
    void storageErrorDetailsStayPrivate() throws Exception {
        when(db.queryForList(contains("FROM kb_doc"), any(Object[].class)))
                .thenReturn(List.of(Map.of("space_id", 4L, "status", "已发布", "bucket", "ontology-docs",
                        "object_key", "space-4/file", "name", "sample.txt", "size_bytes", 3)));
        when(storage.getObjectBytes(anyString(), anyString()))
                .thenThrow(new BusinessException(50032, "sensitive backend information", 502));
        mvc.perform(get(ROOT + "/files/1/download")).andExpect(status().isBadGateway())
                .andExpect(content().string(not(containsString("sensitive"))));
    }
}
