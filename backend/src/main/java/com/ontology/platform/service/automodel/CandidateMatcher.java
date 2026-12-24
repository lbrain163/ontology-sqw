package com.ontology.platform.service.automodel;

import org.springframework.stereotype.Component;

import java.text.Normalizer;
import java.util.*;
import java.util.stream.Collectors;

import static com.ontology.platform.common.JsonUtil.listOfMaps;
import static com.ontology.platform.common.JsonUtil.str;

/** Compares local definitions. A match never carries a decision or changes a candidate. */
@Component
public class CandidateMatcher {
    public String revision(Map<String, Object> snapshot) {
        return ModelData.hash(snapshot);
    }

    public Map<String, Object> match(Map<String, Object> candidates, Map<String, Object> snapshot) {
        var existing = listOfMaps(snapshot.get("objects"));
        var terms = listOfMaps(snapshot.get("terms"));
        var fields = listOfMaps(candidates.get("attributes")).stream()
            .collect(Collectors.groupingBy(a -> str(a, "ownerId")));
        var result = new LinkedHashMap<>(candidates);
        var objects = listOfMaps(candidates.get("objects"));
        for (var obj : objects) {
            var attributes = fields.getOrDefault(str(obj, "candidateId"), List.of());
            obj.put("matches", existing.stream().map(target -> compare(obj, attributes, target, terms))
                .filter(m -> m.score() > 0).sorted(Comparator.comparingInt(Match::score).reversed())
                .map(Match::details).toList());
        }
        result.put("objects", objects);
        return result;
    }

    private record Match(int score, Map<String, Object> details) {}

    private Match compare(Map<String, Object> obj, List<Map<String, Object>> fields,
                          Map<String, Object> target, List<Map<String, Object>> terms) {
        String code = str(target, "code"), name = str(target, "name");
        List<String> reasons = new ArrayList<>(), differences = new ArrayList<>();
        int score = 0;
        if (same(code, str(obj,"code")) || same(code, str(obj,"table"))) {
            reasons.add("对象标识一致：" + code);
            score += 10;
        } else differences.add("已有标识为 " + code);
        String candidateName = str(obj, "name");
        if (same(name, candidateName)) {
            reasons.add("业务名称一致：" + name);
            score += 10;
        } else {
            differences.add("已有名称为“" + name + "”");
            if (name.length() > 1 && candidateName.length() > 1 &&
                    (name.contains(candidateName) || candidateName.contains(name))) {
                reasons.add("名称相近：" + candidateName + " 与 " + name);
                score += 3;
            }
        }
        var aliases = new LinkedHashSet<>(List.of(name, code, str(target,"term")));
        for (var term : terms) {
            if (same(str(term,"name"), str(target,"term")) || same(str(term,"relatedObject"),code)) {
                aliases.add(str(term,"name"));
                aliases.addAll(Arrays.asList(str(term,"synonyms").split("[、，,;；/\\s]+")));
            }
        }
        var sourceAliases = new LinkedHashSet<>(List.of(candidateName, str(obj,"code")));
        if (obj.get("aliases") instanceof List<?> values) values.forEach(v -> sourceAliases.add(String.valueOf(v)));
        for (String alias : sourceAliases) {
            boolean direct = same(alias,candidateName) && same(alias,name)
                || same(alias,str(obj,"code")) && same(alias,code);
            if (!direct && aliases.stream().anyMatch(a -> same(alias,a))) {
                reasons.add("术语或别名相符：" + alias);
                score += 5;
            }
        }
        var attributes = listOfMaps(target.get("attributes"));
        for (var field : fields) {
            for (var attr : attributes) {
                String attrName = str(attr,"name"), key = str(attr,"attrKey");
                boolean keyMatch = same(key,str(field,"attrKey")) || same(key,str(field,"column"));
                boolean nameMatch = same(attrName,str(field,"name"));
                if (!keyMatch && !nameMatch) continue;
                String current = str(attr,"baseType"), proposed = str(field,"baseType");
                boolean typeMatch = same(current,proposed);
                reasons.add((nameMatch ? "属性同名：" : "属性标识相同：") + attrName + (typeMatch ? "（同为 " + current + "）" : ""));
                if (!typeMatch) differences.add(attrName + " 类型不同，已有 " + current + "，候选 " + proposed);
                if (!keyMatch || !nameMatch) differences.add(attrName + " 的已有标识为 " + key + "，需核对含义");
                score += nameMatch ? (typeMatch ? 3 : 2) : 1;
            }
        }
        var details = Map.<String,Object>of("code", code, "name", name, "parent", str(target,"parent"),
            "reasons", reasons, "differences", differences, "attributes", attributes.stream().map(a ->
                Map.of("attrKey", str(a,"attrKey"), "name", str(a,"name"), "baseType", str(a,"baseType"))).toList());
        return new Match(score, details);
    }

    static boolean same(String left, String right) {
        return !left.isBlank() && normalize(left).equals(normalize(right));
    }

    static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[_\\s-]", "");
    }
}
