package com.ontology.platform.service.automodel;

import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static com.ontology.platform.service.automodel.ModelData.*;

/** Only rollback replaces definitions. Auto drafts append strictly to the checked baseline. */
final class SnapshotWriter {
    private final JdbcTemplate db;
    SnapshotWriter(JdbcTemplate db) { this.db = db; }

    static Map<String,Object> merge(Map<String,Object> base, ChangeValidator.Plan plan) {
        var target = parse(json(base));
        var objects = new ArrayList<>(rows(target.get("objects")));
        var relations = new ArrayList<>(rows(target.get("relations")));
        target.put("objects", objects);
        target.put("relations", relations);
        for (var addition : plan.objects()) {
            var obj = new HashMap<>(addition);
            obj.putAll(Map.of("source","数据源建模","parent","物理对象","status","已发布","term","","description","","attributes",List.of()));
            objects.add(obj);
        }
        for (var obj : objects) {
            var attributes = new ArrayList<>(rows(obj.get("attributes")));
            for (var addition : plan.attributes()) {
                if (!addition.get("owner").equals(obj.get("code"))) continue;
                var attr = new HashMap<>(addition);
                attr.remove("owner");
                attr.putAll(Map.of("requiredFlag","否","cardinality","1:1","ruleExpr","—","description","","dtypeName",""));
                attributes.add(attr);
            }
            obj.put("attributes",attributes);
        }
        for (var addition : plan.relations()) {
            var rel = new HashMap<>(addition);
            rel.putAll(Map.of("reversible",false,"reverseName","","description","","target","数据源建模","status","已发布"));
            relations.add(rel);
        }
        return target;
    }

    void append(Map<String,Object> base, Map<String,Object> target) {
        var prior = new HashMap<String,Integer>();
        for (var old : rows(base.get("objects"))) prior.put(str(old,"code"),rows(old.get("attributes")).size());
        for (var obj : rows(target.get("objects"))) {
            String code = str(obj,"code");
            if (!prior.containsKey(code)) {
                db.update("INSERT INTO ont_object_type(code,name,parent,source,status,term,description) VALUES(?,?,?,?,?,?,?)",
                    code,obj.get("name"),obj.get("parent"),obj.get("source"),obj.get("status"),obj.get("term"),obj.get("description"));
            }
            var attrs = rows(obj.get("attributes"));
            int start = prior.getOrDefault(code,0);
            if (start == attrs.size()) continue;
            Long id = db.queryForObject("SELECT id FROM ont_object_type WHERE code=?",Long.class,code);
            for (var a : attrs.subList(start,attrs.size())) {
                db.update("""
                    INSERT INTO ont_attribute(object_type_id,attr_key,name,base_type,required_flag,cardinality,rule_expr,description,dtype_name,sort_order)
                    VALUES(?,?,?,?,?,?,?,?,?,?)
                    """,id,a.get("attrKey"),a.get("name"),a.get("baseType"),a.get("requiredFlag"),a.get("cardinality"),
                    a.get("ruleExpr"),a.get("description"),a.get("dtypeName"),a.get("sortOrder"));
            }
        }
        var relations = rows(target.get("relations"));
        for (var r : relations.subList(rows(base.get("relations")).size(),relations.size())) {
            db.update("""
                INSERT INTO ont_relation(relation_key,name,subject_type,object_type,cardinality,reversible,reverse_name,description,target,status)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                """,r.get("relationKey"),r.get("name"),r.get("subjectType"),r.get("objectType"),r.get("cardinality"),
                r.get("reversible"),r.get("reverseName"),r.get("description"),r.get("target"),r.get("status"));
        }
    }

    void restore(Map<String,Object> target) {
        SnapshotValidator.validate(target);
        for (String table : List.of("ont_attribute","ont_relation","ont_rule","ont_dtype","ont_term",
                "ont_enum_item","ont_enum","ont_object_type")) db.update("DELETE FROM " + table);
        append(Map.of("objects",List.of(),"relations",List.of()),target);
        for (var r : rows(target.get("rules"))) {
            db.update("""
                INSERT INTO ont_rule(name,rule_type,expression,level,enabled,ax_type,domain_type,range_type,dr_cond,join_type,fail_msg,description)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """,r.get("name"),r.get("ruleType"),r.get("expression"),r.get("level"),r.get("enabled"),r.get("axType"),
                r.get("domainType"),r.get("rangeType"),r.get("drCond"),r.get("joinType"),r.get("failMsg"),r.get("description"));
        }
        for (var d : rows(target.get("dtypes"))) {
            db.update("""
                INSERT INTO ont_dtype(code,name,base_type,unit,total_digits,precision_num,min_val,max_val,min_len,max_len,
                    regex_expr,date_format,format_name,enum_type,enum_source,status,description)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,d.get("code"),d.get("name"),d.get("baseType"),d.get("unit"),d.get("totalDigits"),d.get("precisionNum"),
                d.get("minVal"),d.get("maxVal"),d.get("minLen"),d.get("maxLen"),d.get("regexExpr"),d.get("dateFormat"),
                d.get("formatName"),d.get("enumType"),d.get("enumSource"),d.get("status"),d.get("description"));
        }
        for (var t : rows(target.get("terms"))) {
            db.update("INSERT INTO ont_term(name,definition,synonyms,related_object) VALUES(?,?,?,?)",
                t.get("name"),t.get("definition"),t.get("synonyms"),t.get("relatedObject"));
        }
        for (var e : rows(target.get("enums"))) {
            db.update("INSERT INTO ont_enum(name,description) VALUES(?,?)",e.get("name"),e.get("description"));
            Long id = db.queryForObject("SELECT id FROM ont_enum WHERE name=?",Long.class,e.get("name"));
            int i = 0;
            for (var item : (List<?>)e.get("items"))
                db.update("INSERT INTO ont_enum_item(enum_id,item_value,sort_order) VALUES(?,?,?)",id,item,i++);
        }
    }
}
