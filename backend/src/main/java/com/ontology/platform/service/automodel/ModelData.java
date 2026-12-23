package com.ontology.platform.service.automodel;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.ontology.platform.common.BusinessException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

final class ModelData {
    private ModelData() {}
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    static BusinessException invalid() { return new BusinessException(42901, "请核对所选数据源、业务表和提交内容"); }
    static BusinessException stale() { return new BusinessException(42909, "建模范围已变化，请重新选择并确认", 409); }
    static BusinessException unavailable() { return new BusinessException(50301, "本机建模服务未就绪，请稍后重试", 503); }
    static BusinessException missing() { return new BusinessException(40401, "未找到本次建模记录", 404); }
    static void check(boolean ok) { if (!ok) throw invalid(); }
    static String id() { return UUID.randomUUID().toString().replace("-", ""); }
    static String validId(String s) { check(s != null && s.matches("[a-f0-9]{32}")); return s; }
    static String json(Object value) {
        try { return JSON.writeValueAsString(value); }
        catch (Exception e) { throw invalid(); }
    }
    static Map<String,Object> parse(String value) {
        try {
            Map<String,Object> result = JSON.readValue(value,new TypeReference<>() {});
            if (result == null) throw invalid();
            return result;
        } catch (Exception e) { throw invalid(); }
    }
    static String hash(Object value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(json(value).getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw invalid(); }
    }
    static String str(Map<String,Object> m, String key) {
        if (m.get(key) instanceof String s && !s.isBlank()) return s;
        throw invalid();
    }
    @SuppressWarnings("unchecked")
    static Map<String,Object> map(Object v) {
        if (!(v instanceof Map<?,?>)) throw invalid();
        return (Map<String,Object>) v;
    }
    static List<Map<String,Object>> rows(Object v) {
        if (!(v instanceof List<?> list)) throw invalid();
        return list.stream().map(ModelData::map).toList();
    }
    static long number(Map<String,Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Integer || v instanceof Long) return ((Number) v).longValue();
        throw invalid();
    }
    static void keys(Map<String,Object> m,String... allowed) {
        check(m.keySet().equals(Set.of(allowed)));
    }
}
