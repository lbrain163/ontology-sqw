package com.ontology.platform.service.automodel;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.ontology.platform.service.automodel.ModelData.*;

@Service
public class ModelScopeService {
    private final ModelAccess access;
    private final ModelSourceService sources;
    private final JdbcTemplate db;

    public ModelScopeService(ModelAccess access, ModelSourceService sources, JdbcTemplate db) {
        this.access = access;
        this.sources = sources;
        this.db = db;
    }

    public static List<Map<String,Object>> select(List<Map<String,Object>> tables, List<?> ids) {
        check(!ids.isEmpty() && ids.size()<=100 && ids.stream().allMatch(String.class::isInstance));
        var requested = new HashSet<>(ids);
        check(requested.size()==ids.size());
        var result = tables.stream().filter(t->requested.remove(str(t,"tableId")))
                .sorted(Comparator.comparing(t->str(t,"name"))).toList();
        check(requested.isEmpty());
        return result;
    }

    public static int count(List<Map<String,Object>> tables) {
        return tables.stream().mapToInt(t->rows(t.get("columns")).size()).sum();
    }

    // Explicit projection at the last hop. Labels, customer IDs, samples and raw catalog records stay local.
    public static List<Map<String,Object>> payload(List<Map<String,Object>> selected) {
        check(!selected.isEmpty());
        return selected.stream().map(t->{
            var columns = rows(t.get("columns")).stream().map(c -> Map.of(
                    "name",str(c,"name"),"data_type",str(c,"data_type"),
                    "description",c.getOrDefault("description",""))).toList();
            check(!columns.isEmpty());
            return Map.of("name",str(t,"name"),"description",t.getOrDefault("description",""),"columns",columns);
        }).toList();
    }

    public Map<String,Object> create(Map<String,Object> body) {
        keys(body,"sourceId","revision","tableIds");
        if (!(body.get("tableIds") instanceof List<?> ids) || ids.isEmpty()) throw invalid();
        var source = sources.source(number(body,"sourceId"),true);
        if (!source.revision().equals(body.get("revision"))) throw stale();
        var selected = select(source.tables(),ids);
        var expires = Instant.now().plus(15,ChronoUnit.MINUTES);
        var scope = Map.<String,Object>of("scopeId",id(),"revision",source.revision(),
                "sourceId",source.id(),"sourceName",source.name(),"database",source.database(),
                "tables",selected,"fieldCount",count(selected),"models",source.models(),"expiresAt",expires.toString());
        db.update("INSERT INTO ont_auto_scope(scope_id,tenant_id,user_id,source_id,scope_json,expires_at) VALUES (?,?,?,?,?,?)",
                scope.get("scopeId"),access.tenant(),access.user(),source.id(),json(scope),java.sql.Timestamp.from(expires));
        return scope;
    }

    Map<String,Object> confirmed(String scopeId) {
        var scope = db.queryForList("""
                SELECT scope_json FROM ont_auto_scope
                WHERE scope_id=? AND tenant_id=? AND user_id=? AND expires_at>CURRENT_TIMESTAMP
                """, validId(scopeId), access.tenant(), access.user())
                .stream().findFirst().map(r->parse(str(r,"scope_json"))).orElseThrow(ModelData::stale);
        scope.put("generation",verify(scope));
        return scope;
    }

    long verify(Map<String,Object> scope) {
        var source = sources.source(number(scope,"sourceId"),true);
        if (!source.revision().equals(scope.get("revision"))) throw stale();
        var original = rows(scope.get("tables"));
        var selected = select(source.tables(),original.stream().map(t->str(t,"tableId")).toList());
        if (!selected.equals(original)) throw stale();
        return source.generation();
    }

    private static void validateFields(Map<String,Object> entry,String key) {
        check(str(entry,"name").length() <= 128 && str(entry,"evidence").length() <= 4096
                && str(entry,key).matches("[a-zA-Z][a-zA-Z0-9_]{0,63}"));
    }

    public static void checkReferences(List<Map<String,Object>> tables, Map<String,Object> candidates) {
        var columns = new HashMap<String,Set<String>>();
        for (var t : tables) {
            var names = new HashSet<String>();
            for (var c : rows(t.get("columns"))) names.add(str(c,"name"));
            columns.put(str(t,"name"),names);
        }
        var owners = new HashMap<String,String>();
        var ids = new HashSet<String>();
        for (var o : rows(candidates.get("objects"))) {
            validateFields(o,"code");
            var table = str(o,"table");
            var id = str(o,"candidateId");
            check(columns.containsKey(table) && ids.add(id));
            owners.put(id,table);
        }
        check(!owners.isEmpty());
        for (var a : rows(candidates.get("attributes"))) {
            validateFields(a,"attrKey");
            check(Set.of("String","Integer","Number","Decimal","Boolean","Date","DateTime","Enum").contains(str(a,"baseType")));
            String table = str(a,"table");
            check(ids.add(str(a,"candidateId")) && table.equals(owners.get(str(a,"ownerId")))
                    && columns.get(table).contains(str(a,"column")));
        }
        for (var rel : rows(candidates.get("relations"))) {
            validateFields(rel,"relationKey");
            check(Set.of("1:1","N:1","1:N","N:N").contains(str(rel,"cardinality")));
            String table = str(rel,"table"), target = str(rel,"targetTable");
            check(!table.equals(target) && ids.add(str(rel,"candidateId"))
                    && table.equals(owners.get(str(rel,"subjectId"))) && target.equals(owners.get(str(rel,"objectId")))
                    && columns.get(table).contains(str(rel,"column"))
                    && columns.get(target).contains(str(rel,"targetColumn")));
        }
    }
}
