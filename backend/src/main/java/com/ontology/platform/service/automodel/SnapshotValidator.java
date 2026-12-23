package com.ontology.platform.service.automodel;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontology.platform.common.BusinessException;
import java.util.*;

import static com.ontology.platform.service.automodel.ModelData.*;

/** No permissive conversion or skipped rows are allowed before the destructive restore. */
public final class SnapshotValidator {
    private SnapshotValidator() {}
    private static final ObjectMapper STRICT = new ObjectMapper()
        .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    public static Map<String,Object> read(String json) {
        try {
            Map<String,Object> snapshot = STRICT.readValue(json, new TypeReference<>() {});
            validate(snapshot);
            return snapshot;
        } catch (Exception ex) {
            throw new BusinessException(42011,"版本快照不完整或引用失效，已阻止回滚");
        }
    }

    static void validate(Map<String,Object> snapshot) {
        keys(snapshot,"objects","relations","rules","dtypes","terms","enums");
        Set<String> codes = unique(), relations = unique(), enums = unique(), dtypes = unique();
        for (var obj : rows(snapshot.get("objects"))) {
            shape(obj,"code name parent source status term description attributes");
            check(codes.add(identifier(obj,"code")));
            Set<String> keys = unique();
            int previousOrder = Integer.MIN_VALUE;
            for (var attr : rows(obj.get("attributes"))) {
                shape(attr,"attrKey name baseType requiredFlag cardinality ruleExpr description dtypeName sortOrder");
                check(keys.add(str(attr,"attrKey")) && attr.get("sortOrder") instanceof Integer);
                str(attr,"baseType");
                int order = (Integer) attr.get("sortOrder");
                check(order >= previousOrder);
                previousOrder = order;
            }
        }
        check(!codes.isEmpty());
        for (var rel : rows(snapshot.get("relations"))) {
            shape(rel,"relationKey name subjectType objectType cardinality reversible reverseName description target status");
            check(relations.add(identifier(rel,"relationKey")) && rel.get("reversible") instanceof Boolean);
            check(codes.contains(identifier(rel,"subjectType")) && codes.contains(identifier(rel,"objectType")));
        }
        for (var row : rows(snapshot.get("rules"))) {
            shape(row,"name ruleType expression level enabled axType domainType rangeType drCond joinType failMsg description");
            check(row.get("enabled") instanceof Boolean);
        }
        for (var row : rows(snapshot.get("dtypes"))) {
            shape(row,"code name baseType unit totalDigits precisionNum minVal maxVal minLen maxLen regexExpr dateFormat formatName enumType enumSource status description");
            check(dtypes.add(str(row,"name")));
        }
        for (var row : rows(snapshot.get("terms"))) shape(row,"name definition synonyms relatedObject");
        for (var row : rows(snapshot.get("enums"))) {
            shape(row,"name description items");
            check(enums.add(str(row,"name")) && row.get("items") instanceof List<?> list && list.stream().allMatch(item -> item instanceof String value && fits(value,128)));
        }
    }

    private static Set<String> unique() { return new TreeSet<>(String.CASE_INSENSITIVE_ORDER); }

    private static String identifier(Map<String,Object> row, String key) {
        String value = str(row,key);
        check(value.length() <= 64 && value.matches("[\\p{L}\\p{N}_.:-]+"));
        return value;
    }

    private static final Set<String> NON_TEXT = Set.of("attributes","sortOrder","reversible","enabled","items");
    private static void shape(Map<String,Object> row, String schema) {
        keys(row,schema.split(" "));
        str(row,"name");
        for (var entry : row.entrySet()) {
            String field = entry.getKey();
            if (NON_TEXT.contains(field)) continue;
            // Reject data that would be truncated or fail only after the operation was scheduled.
            int width = switch (field) {
                case "requiredFlag" -> 8;
                case "status","cardinality","level","joinType","totalDigits","precisionNum","minLen","maxLen" -> 16;
                case "baseType","ruleType","unit","minVal","maxVal","enumSource" -> 32;
                case "code" -> row.containsKey("unit") ? 32 : 64;
                case "source","attrKey","relationKey","subjectType","objectType","axType","domainType","dateFormat","formatName" -> 64;
                case "name","parent","term","dtypeName","reverseName","rangeType","enumType" -> 128;
                case "ruleExpr","target","regexExpr","synonyms","relatedObject" -> 255;
                case "description" -> row.containsKey("items") ? 255 : 512;
                case "expression","drCond","failMsg","definition" -> 512;
                default -> throw invalid();
            };
            check(entry.getValue() instanceof String text && fits(text,width));
        }
    }

    private static boolean fits(String text,int width) {
        return text.codePointCount(0,text.length()) <= width;
    }
}
