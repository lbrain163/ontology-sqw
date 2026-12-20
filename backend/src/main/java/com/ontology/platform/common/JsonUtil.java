package com.ontology.platform.common;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * JSON 序列化/反序列化与 Map 取值工具类。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>维护全局共享的 Jackson {@link ObjectMapper} 实例，统一日期格式与时区。</li>
 *   <li>提供对象转 JSON、JSON 转 Map/List/MapList 的便捷方法，解析失败时返回空集合而非抛异常。</li>
 *   <li>提供从 {@code Map<String, Object>} 中安全读取字符串、数字、布尔值的辅助方法。</li>
 * </ul>
 *
 * <p>说明：{@link #toJson(Object)} 序列化失败时抛出 {@link BusinessException}（错误码 50001）；
 * 其余解析与取值方法均采用容错策略，返回空值或默认值。</p>
 */
public final class JsonUtil {

    /** 全局共享的 ObjectMapper 实例，已注册 JDK8 时间模块并统一日期格式与时区。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static {
        // 自动注册可发现的 Jackson 模块（如 Java 8 日期时间类型支持）
        MAPPER.findAndRegisterModules();
        // 日期不序列化为时间戳，而是按下方日期格式输出字符串
        MAPPER.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        // 统一日期格式：yyyy-MM-dd HH:mm:ss.SSS，时区固定为 Asia/Shanghai
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
        fmt.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));
        MAPPER.setDateFormat(fmt);
    }

    /**
     * 私有构造器，禁止实例化工具类。
     */
    private JsonUtil() {
    }

    /**
     * 获取全局共享的 ObjectMapper 实例。
     *
     * @return ObjectMapper 实例（请勿修改其配置）
     */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * 将对象序列化为 JSON 字符串。
     *
     * @param value 待序列化对象，允许为 null
     * @return JSON 字符串；当 value 为 null 时返回 null
     * @throws BusinessException 序列化失败时抛出，错误码 50001
     */
    public static String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new BusinessException(50001, "JSON 序列化失败：" + e.getMessage());
        }
    }

    /**
     * 将 JSON 字符串解析为键值 Map。
     *
     * <p>输入为 null/空白或解析失败时返回空的有序 Map，不抛出异常。</p>
     *
     * @param json JSON 字符串
     * @return 解析后的 LinkedHashMap，失败时为空 Map
     */
    public static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    /**
     * 将 JSON 数组字符串解析为 List。
     *
     * <p>输入为 null/空白或解析失败时返回空列表，不抛出异常。</p>
     *
     * @param json JSON 数组字符串
     * @return 解析后的 List，失败时为空列表
     */
    public static List<Object> parseList(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return MAPPER.readValue(json, new TypeReference<List<Object>>() {
            });
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /**
     * 将 JSON 数组字符串解析为 Map 列表。
     *
     * <p>输入为 null/空白或解析失败时返回空列表，不抛出异常。</p>
     *
     * @param json JSON 数组字符串
     * @return 解析后的 Map 列表，失败时为空列表
     */
    public static List<Map<String, Object>> parseMapList(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return MAPPER.readValue(json, new TypeReference<List<Map<String, Object>>>() {
            });
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /**
     * 从 Map 中读取字符串值（去除首尾空白）。
     *
     * @param map 数据 Map，允许为 null
     * @param key 键名
     * @return 字符串值；Map 为 null、键不存在或值为 null 时返回空字符串 ""
     */
    public static String str(Map<String, Object> map, String key) {
        if (map == null) {
            return "";
        }
        Object v = map.get(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    /**
     * 从 Map 中读取字符串值，空值时返回默认值。
     *
     * @param map          数据 Map，允许为 null
     * @param key          键名
     * @param defaultValue 值为空时使用的默认值
     * @return 非空字符串值或 defaultValue
     */
    public static String str(Map<String, Object> map, String key, String defaultValue) {
        String v = str(map, key);
        return v.isEmpty() ? defaultValue : v;
    }

    /**
     * 从 Map 中读取 long 类型值。
     *
     * @param map          数据 Map，允许为 null
     * @param key          键名
     * @param defaultValue 值缺失或无法解析为数字时的默认值
     * @return long 值或 defaultValue
     */
    public static long lng(Map<String, Object> map, String key, long defaultValue) {
        if (map == null) {
            return defaultValue;
        }
        Object v = map.get(key);
        if (v == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    /**
     * 从 Map 中读取 int 类型值（基于 {@link #lng} 转换后强转）。
     *
     * @param map          数据 Map，允许为 null
     * @param key          键名
     * @param defaultValue 值缺失或无法解析时的默认值
     * @return int 值或 defaultValue
     */
    public static int intVal(Map<String, Object> map, String key, int defaultValue) {
        return (int) lng(map, key, defaultValue);
    }

    /**
     * 从 Map 中读取 double 类型值。
     *
     * @param map          数据 Map，允许为 null
     * @param key          键名
     * @param defaultValue 值缺失或无法解析时的默认值
     * @return double 值或 defaultValue
     */
    public static double dbl(Map<String, Object> map, String key, double defaultValue) {
        if (map == null) {
            return defaultValue;
        }
        Object v = map.get(key);
        if (v == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    /**
     * 从 Map 中读取布尔值。
     *
     * <p>识别规则：</p>
     * <ul>
     *   <li>值为 Boolean 类型时直接返回。</li>
     *   <li>字符串（忽略大小写）为 1/true/yes/是/on 时返回 true。</li>
     *   <li>字符串（忽略大小写）为 0/false/no/否/off 时返回 false。</li>
     *   <li>其它情况返回 defaultValue。</li>
     * </ul>
     *
     * @param map          数据 Map，允许为 null
     * @param key          键名
     * @param defaultValue 无法识别时的默认值
     * @return 布尔值或 defaultValue
     */
    public static boolean bool(Map<String, Object> map, String key, boolean defaultValue) {
        if (map == null) {
            return defaultValue;
        }
        Object v = map.get(key);
        if (v == null) {
            return defaultValue;
        }
        // Boolean 类型直接返回
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        String s = String.valueOf(v).trim().toLowerCase();
        // 真值字符串识别
        if ("1".equals(s) || "true".equals(s) || "yes".equals(s) || "是".equals(s) || "on".equals(s)) {
            return true;
        }
        // 假值字符串识别
        if ("0".equals(s) || "false".equals(s) || "no".equals(s) || "否".equals(s) || "off".equals(s)) {
            return false;
        }
        return defaultValue;
    }

    /**
     * 将任意对象转换为 {@code List<Map<String, Object>>}。
     *
     * <p>仅保留列表中元素为 Map 的项，并将其键统一转为字符串、值保持原样，放入 LinkedHashMap 中；
     * 非 List 输入返回空列表。</p>
     *
     * @param value 待转换对象（通常为 JSON 反序列化后的 List）
     * @return 转换后的 Map 列表，非 List 或元素非 Map 时被忽略
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> listOfMaps(Object value) {
        if (value instanceof List<?>) {
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : (List<?>) value) {
                if (item instanceof Map<?, ?>) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> e : ((Map<?, ?>) item).entrySet()) {
                        m.put(String.valueOf(e.getKey()), e.getValue());
                    }
                    result.add(m);
                }
            }
            return result;
        }
        return new ArrayList<>();
    }

    /**
     * 将任意对象安全转换为 {@code Map<String, Object>}。
     *
     * <p>若对象是 Map，则将其键统一转为字符串、值保持原样，放入 LinkedHashMap 返回；
     * 否则返回空 Map。</p>
     *
     * @param value 待转换对象
     * @return 转换后的 Map，非 Map 输入返回空 Map
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?>) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) value).entrySet()) {
                m.put(String.valueOf(e.getKey()), e.getValue());
            }
            return m;
        }
        return new LinkedHashMap<>();
    }
}
