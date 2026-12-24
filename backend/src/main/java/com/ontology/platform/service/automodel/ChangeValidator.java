package com.ontology.platform.service.automodel;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.JsonUtil;
import org.springframework.stereotype.Component;
import java.util.*;

import static com.ontology.platform.service.automodel.CandidateMatcher.same;
import static com.ontology.platform.service.automodel.ModelData.*;

/** Resolve user choices against the saved task, never against browser-supplied source metadata. */
@Component
class ChangeValidator {
    private static final Set<String> TYPES = Set.of("String","Integer","Number","Decimal","Boolean","Date","DateTime","Enum");
    private static final Set<String> CARDS = Set.of("1:1","1:N","N:1","N:N");

    record Plan(List<Map<String,Object>> objects, List<Map<String,Object>> attributes,
                List<Map<String,Object>> relations) {}

    Plan validate(Map<String,Object> job, Map<String,Object> decisions, Map<String,Object> snapshot) {
        if (!Set.of("ready","partial").contains(str(job,"state"))) throw invalid();
        keys(decisions,"objects","attributes","relations");
        var candidates = map(job.get("candidates"));
        ModelScopeService.checkReferences(rows(map(job.get("scope")).get("tables")),candidates);
        var plan = new Plan(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        var selected = new HashMap<String,String>();
        var existing = new HashMap<String,Map<String,Object>>();
        var fields = new HashMap<String,List<Map<String,Object>>>();
        for (var obj : rows(snapshot.get("objects"))) {
            String code = str(obj,"code");
            existing.put(code,obj);
            fields.put(code,new ArrayList<>(rows(obj.get("attributes"))));
        }

        var objects = index(candidates, "objects");
        for (var choice : rows(decisions.get("objects"))) {
            String id = str(choice,"candidateId");
            take(objects,id);
            if ("reuse".equals(str(choice,"action"))) {
                keys(choice,"candidateId","action","targetCode");
                String code = str(choice,"targetCode");
                if (!existing.containsKey(code)) throw reject("复用对象已变化，请重新选择");
                if (selected.containsValue(code)) throw reject("多个候选复用了同一对象，请分别选择目标");
                selected.put(id,code);
            } else {
                keys(choice,"candidateId","action","code","name");
                check("create".equals(choice.get("action")));
                String code = key(choice,"code"), name = label(choice);
                for (var obj : existing.values()) ensureDistinct(obj,"code",code,name);
                for (var obj : plan.objects()) ensureDistinct(obj,"code",code,name);
                fields.put(code,new ArrayList<>());
                selected.put(id,code);
                plan.objects().add(Map.of("code",code,"name",name));
            }
        }

        var attributes = index(candidates,"attributes");
        for (var choice : rows(decisions.get("attributes"))) {
            keys(choice,"candidateId","ownerId","attrKey","name","baseType");
            var source = take(attributes,str(choice,"candidateId"));
            String owner = endpoint(source,choice,"ownerId",selected);
            String key = key(choice,"attrKey"), name = label(choice), type = str(choice,"baseType");
            if (!TYPES.contains(type)) throw reject("请选择有效的属性类型");
            int order = -1;
            for (var old : fields.get(owner)) {
                ensureDistinct(old,"attrKey",key,name);
                order = Math.max(order, JsonUtil.intVal(old,"sortOrder",0));
            }
            if (order == Integer.MAX_VALUE) throw reject("属性排序已达上限");
            Map<String,Object> attr = Map.of("owner",owner,"attrKey",key,"name",name,"baseType",type,"sortOrder",order+1);
            fields.get(owner).add(attr);
            plan.attributes().add(attr);
        }

        var relations = index(candidates,"relations");
        var known = new ArrayList<>(rows(snapshot.get("relations")));
        for (var choice : rows(decisions.get("relations"))) {
            keys(choice,"candidateId","subjectId","objectId","relationKey","name","cardinality","reason");
            var source = take(relations,str(choice,"candidateId"));
            String subject = endpoint(source,choice,"subjectId",selected);
            String object = endpoint(source,choice,"objectId",selected);
            check(!subject.equals(object) && !source.get("table").equals(source.get("targetTable")));
            String key = key(choice,"relationKey"), name = label(choice), card = str(choice,"cardinality");
            if (!CARDS.contains(card)) throw reject("请确认关系基数");
            if (!(choice.get("reason") instanceof String reason) || reason.length() > 512) throw invalid();
            for (var old : known) {
                ensureDistinct(old,"relationKey",key,name);
                if (same(name,JsonUtil.str(old,"reverseName"))) throw reject("与已有反向关系同名，请核对：" + name);
                String a = str(old,"subjectType"), b = str(old,"objectType");
                boolean pair = a.equalsIgnoreCase(subject) && b.equalsIgnoreCase(object)
                    || a.equalsIgnoreCase(object) && b.equalsIgnoreCase(subject);
                if (pair && (reason.isBlank() || same(name,str(source,"name")))) {
                    throw reject("两端已有关系“" + old.get("name") + "”，请改名并说明不同的业务含义");
                }
            }
            Map<String,Object> rel = Map.of("subjectType",subject,"objectType",object,"name",name,
                "relationKey",key,"cardinality",card);
            known.add(rel);
            plan.relations().add(rel);
        }
        if (plan.objects().isEmpty() && plan.attributes().isEmpty() && plan.relations().isEmpty())
            throw reject("请至少确认一项新增内容");
        return plan;
    }

    private static String endpoint(Map<String,Object> source, Map<String,Object> decision, String role,
                                    Map<String,String> selected) {
        String id = str(source,role);
        if (!id.equals(decision.get(role)) || !selected.containsKey(id)) throw reject("请重新核对候选的来源字段及关联对象");
        return selected.get(id);
    }

    private static Map<String,Map<String,Object>> index(Map<String,Object> candidates, String section) {
        var byId = new HashMap<String,Map<String,Object>>();
        for (var candidate : rows(candidates.get(section))) {
            check(byId.put(str(candidate,"candidateId"), candidate) == null);
        }
        return byId;
    }

    private static Map<String,Object> take(Map<String,Map<String,Object>> byId, String id) {
        var candidate = byId.remove(id);
        if (candidate == null) throw reject("候选已失效或重复，请重新审核");
        return candidate;
    }

    private static void ensureDistinct(Map<String,Object> old, String field, String key, String name) {
        if (same(key,str(old,field)) || same(name,str(old,"name"))) throw reject("标识或名称冲突，请核对：" + old.get("name"));
    }

    private static String label(Map<String,Object> choice) {
        String name = str(choice,"name");
        check(name.length() <= 128 && name.equals(name.strip()) && name.chars().noneMatch(Character::isISOControl));
        return name;
    }

    private static String key(Map<String,Object> choice, String field) {
        String key = str(choice,field);
        if (!key.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}")) throw reject("标识需以字母开头，限 64 位字母、数字或下划线");
        return key;
    }

    private static BusinessException reject(String message) { return new BusinessException(42030,message); }
}
