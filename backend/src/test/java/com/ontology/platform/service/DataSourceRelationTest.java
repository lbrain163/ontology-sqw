package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.config.AppProperties;
import com.ontology.platform.config.PublicSandbox;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 数据源关系映射与多映射同步任务配置测试。
 */
class DataSourceRelationTest {

    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final GraphService graph = mock(GraphService.class);
    private final AuditService audit = mock(AuditService.class);
    private final DataSourceService service = new DataSourceService(
            db, graph, audit, mock(AppProperties.class), mock(PublicSandbox.class));

    /**
     * 构造字段映射行测试数据。
     */
    private Map<String, Object> mappingRow(long id, long dsId, String name, String target) {
        Map<String, Object> row = new HashMap<>();
        row.put("id", id);
        row.put("datasource_id", dsId);
        row.put("name", name);
        row.put("target_object", target);
        row.put("source_table", target.toLowerCase() + "_table");
        row.put("mappings_json", "[]");
        return row;
    }

    /**
     * 构造本体关系定义行测试数据。
     */
    private Map<String, Object> relationRow(String key, String name, String subject, String object) {
        Map<String, Object> row = new HashMap<>();
        row.put("relation_key", key);
        row.put("name", name);
        row.put("subject_type", subject);
        row.put("object_type", object);
        return row;
    }

    /**
     * 关系两端映射目标类型与本体关系不兼容时，应拒绝保存并返回 45034。
     */
    @Test
    void relationMappingRejectsIncompatibleObjectType() {
        when(db.queryForList("SELECT * FROM ds_mapping WHERE id = ?", 11L))
                .thenReturn(List.of(mappingRow(11, 1, "站点映射", "Site")));
        when(db.queryForList("SELECT * FROM ds_mapping WHERE id = ?", 12L))
                .thenReturn(List.of(mappingRow(12, 1, "站点映射2", "Site")));
        when(db.queryForList("SELECT * FROM ont_relation WHERE relation_key = ?", "hasDevice"))
                .thenReturn(List.of(relationRow("hasDevice", "部署设备", "Site", "Device")));
        when(graph.isTypeCompatible("Site", "Site")).thenReturn(true);
        when(graph.isTypeCompatible("Site", "Device")).thenReturn(false);

        Map<String, Object> body = new HashMap<>();
        body.put("dsId", 1);
        body.put("relationKey", "hasDevice");
        body.put("subjectMappingId", 11);
        body.put("subjectColumn", "id");
        body.put("objectMappingId", 12);
        body.put("objectColumn", "site_id");

        BusinessException ex = assertThrows(BusinessException.class, () -> service.saveRelationMapping(0, body));
        assertEquals(45034, ex.getCode());
        assertTrue(ex.getMessage().contains("终点对象类型"));
    }

    /**
     * 关系映射合法保存时自动生成可读名称，并回填关联后的数据源与映射信息。
     */
    @Test
    void relationMappingPersistsWithGeneratedName() {
        when(db.queryForList("SELECT * FROM ds_mapping WHERE id = ?", 11L))
                .thenReturn(List.of(mappingRow(11, 1, "站点映射", "Site")));
        when(db.queryForList("SELECT * FROM ds_mapping WHERE id = ?", 12L))
                .thenReturn(List.of(mappingRow(12, 1, "设备映射", "Device")));
        when(db.queryForList("SELECT * FROM ont_relation WHERE relation_key = ?", "hasDevice"))
                .thenReturn(List.of(relationRow("hasDevice", "部署设备", "Site", "Device")));
        when(graph.isTypeCompatible("Site", "Site")).thenReturn(true);
        when(graph.isTypeCompatible("Device", "Device")).thenReturn(true);
        when(db.queryForObject(startsWith("SELECT id FROM ds_relation_mapping"), eq(Long.class), anyString(), eq("hasDevice")))
                .thenReturn(50L);
        Map<String, Object> saved = new HashMap<>();
        saved.put("id", 50L);
        saved.put("name", "部署设备：站点映射.id → 设备映射.site_id");
        saved.put("datasource_id", 1L);
        saved.put("relation_key", "hasDevice");
        saved.put("subject_mapping_id", 11L);
        saved.put("subject_column", "id");
        saved.put("object_mapping_id", 12L);
        saved.put("object_column", "site_id");
        saved.put("status", "启用");
        saved.put("ds_name", "测试数据源");
        when(db.queryForList(startsWith("SELECT r.*, d.name AS ds_name"))).thenReturn(List.of(saved));

        Map<String, Object> body = new HashMap<>();
        body.put("dsId", 1);
        body.put("relationKey", "hasDevice");
        body.put("subjectMappingId", 11);
        body.put("subjectColumn", "id");
        body.put("objectMappingId", 12);
        body.put("objectColumn", "site_id");

        Map<String, Object> result = service.saveRelationMapping(0, body);
        assertEquals(50L, result.get("id"));
        assertEquals("部署设备：站点映射.id → 设备映射.site_id", result.get("name"));
        verify(db).update(startsWith("INSERT INTO ds_relation_mapping"), any(Object[].class));
    }

    /**
     * 同步任务未选择任何字段映射时应拒绝保存，返回 45022。
     */
    @Test
    void syncTaskRequiresAtLeastOneMapping() {
        Map<String, Object> body = new HashMap<>();
        body.put("name", "空映射任务");
        body.put("dsId", 1);
        BusinessException ex = assertThrows(BusinessException.class, () -> service.saveSyncTask(0, body));
        assertEquals(45022, ex.getCode());
    }

    /**
     * 同步任务支持一次绑定多个字段映射，并在列表结果中返回完整 mappingIds。
     */
    @Test
    void syncTaskPersistsMultipleMappings() {
        when(db.queryForList("SELECT * FROM ds_mapping WHERE id = ?", 11L))
                .thenReturn(List.of(mappingRow(11, 7, "站点映射", "Site")));
        when(db.queryForList("SELECT * FROM ds_mapping WHERE id = ?", 12L))
                .thenReturn(List.of(mappingRow(12, 7, "设备映射", "Device")));
        when(db.queryForObject(startsWith("SELECT id FROM ds_sync_task"), eq(Long.class), anyString()))
                .thenReturn(20L);
        Map<String, Object> task = new HashMap<>();
        task.put("id", 20L);
        task.put("name", "站点设备联合同步");
        task.put("datasource_id", 7L);
        task.put("mapping_id", 11L);
        task.put("source_desc", "主库");
        task.put("target_desc", "Site/Device");
        task.put("frequency", "每 10 分钟");
        task.put("status", "启用");
        when(db.queryForList(contains("FROM ds_sync_task t"))).thenReturn(List.of(task));
        when(db.queryForList("SELECT task_id, mapping_id FROM ds_sync_task_mapping ORDER BY id"))
                .thenReturn(List.of(Map.of("task_id", 20L, "mapping_id", 11L),
                        Map.of("task_id", 20L, "mapping_id", 12L)));

        Map<String, Object> body = new HashMap<>();
        body.put("name", "站点设备联合同步");
        body.put("dsId", 7);
        body.put("mappingIds", List.of(11, 12));
        body.put("source", "主库");
        body.put("target", "Site/Device");

        Map<String, Object> result = service.saveSyncTask(0, body);
        assertEquals(20L, result.get("id"));
        assertEquals(List.of(11L, 12L), result.get("mappingIds"));
        verify(db).update(eq("DELETE FROM ds_sync_task_mapping WHERE task_id = ?"), eq(20L));
        verify(db).update(eq("INSERT INTO ds_sync_task_mapping (task_id, mapping_id) VALUES (?,?)"), eq(20L), eq(11L));
        verify(db).update(eq("INSERT INTO ds_sync_task_mapping (task_id, mapping_id) VALUES (?,?)"), eq(20L), eq(12L));
    }

    /**
     * 图谱节点 URI 构建规则：空白字符替换为下划线，且带租户前缀。
     */
    @Test
    void graphNodeUriNormalizesWhitespace() {
        assertEquals("urn:ontology:abox:default:site_001",
                GraphService.aboxNodeUri("default", "site 001"));
    }
}
