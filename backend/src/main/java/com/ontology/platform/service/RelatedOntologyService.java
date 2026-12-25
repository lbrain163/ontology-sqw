package com.ontology.platform.service;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 面向工作流问数的只读实例图，不接受自定义查询语句或用户输入的授权条件。 */
@Service
public class RelatedOntologyService {
    private static final Set<String> CHOICES = Set.of("Project", "Site", "Device", "BackupPower");
    private final JdbcTemplate jdbc;
    private final GraphService graph;

    public RelatedOntologyService(JdbcTemplate jdbc, GraphService graph) {
        this.jdbc = jdbc;
        this.graph = graph;
    }

    public Map<String, Object> read(String tenant, String userId, String encodedScope, Object objectTypes) {
        authorize(tenant, userId, encodedScope);
        if (!(objectTypes instanceof List<?> selected) || selected.isEmpty()
                || selected.stream().anyMatch(item -> !(item instanceof String s) || !CHOICES.contains(s))) {
            throw new BusinessException(41000, "请选择项目、站点、设备或备电设备");
        }
        Set<String> types = new LinkedHashSet<>();
        selected.forEach(item -> types.add((String) item));
        expandTypes(types);
        return graph.relatedInstances(tenant, types);
    }

    // 内部回调默认使用系统身份，这里必须核对从原请求透传的用户和数据范围。
    private void authorize(String tenant, String userId, String encodedScope) {
        if (tenant == null || !tenant.matches("[A-Za-z0-9._-]{1,64}")
                || userId == null || !userId.matches("[1-9][0-9]{0,17}") || encodedScope == null) {
            throw denied();
        }
        String scope;
        try {
            scope = UriUtils.decode(encodedScope, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            throw denied();
        }
        // 当前库只有描述性范围，没有可用于核验项目归属的授权明细。不能将局部范围解释为全租户。
        if (!"全部数据".equals(scope) && !"全部".equals(scope)) {
            throw denied();
        }
        Integer allowed = jdbc.queryForObject("""
                SELECT COUNT(*) FROM sys_user
                WHERE id = ? AND status = '正常' AND role_code <> 'readonly' AND data_scope = ?
                """, Integer.class, Long.parseLong(userId), scope);
        if (!Integer.valueOf(1).equals(allowed)) {
            throw denied();
        }
    }

    private static BusinessException denied() {
        return new BusinessException(40300, "当前账号未获得此范围的本体问数权限", 403);
    }

    /** 沿实际模型展开 Device 的子类，节点仍以租户图谱中的已入库实例为准。 */
    private void expandTypes(Set<String> types) {
        Map<String, List<String>> children = new HashMap<>();
        Set<String> known = new HashSet<>();
        for (var row : jdbc.queryForList("SELECT code, parent FROM ont_object_type")) {
            String code = JsonUtil.str(row, "code");
            known.add(code);
            children.computeIfAbsent(JsonUtil.str(row, "parent"), ignored -> new ArrayList<>()).add(code);
        }
        if (!known.containsAll(types)) {
            throw new BusinessException(41005, "本体对象类型已失效，请检查工作流查询范围");
        }
        if (!types.contains("Device")) return;
        ArrayDeque<String> queue = new ArrayDeque<>();
        queue.add("Device");
        Set<String> visited = new HashSet<>(Set.of("Project", "Site", "Device"));
        while (!queue.isEmpty()) {
            String parent = queue.remove();
            for (String child : children.getOrDefault(parent, List.of())) {
                if (visited.add(child)) {
                    types.add(child);
                    queue.add(child);
                }
            }
        }
    }
}
