package com.ontology.platform.common;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ontology.platform.config.AppProperties;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JWT 令牌工具类。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>生成基于 HS256（HMAC-SHA256）签名的 JWT 访问令牌，自动写入签发时间 iat 与过期时间 exp。</li>
 *   <li>解析并校验 JWT 令牌：验证格式、签名（常量时间比较）与过期时间，返回载荷 Map。</li>
 *   <li>提供 SHA-256 哈希计算方法，供密码摘要等场景使用。</li>
 * </ul>
 *
 * <p>依赖配置：{@link AppProperties} 中的 {@code jwtSecret}（签名密钥）与 {@code jwtExpireHours}（有效期小时数）。</p>
 */
@Component
public class JwtUtil {

    /** 复用的 JSON 序列化器，用于 header/payload 的 JSON 编解码。 */
    private static final ObjectMapper MAPPER = JsonUtil.mapper();
    /** 应用配置属性，提供 JWT 密钥与有效期。 */
    private final AppProperties properties;

    /**
     * 构造器注入配置属性。
     *
     * @param properties 应用配置属性
     */
    public JwtUtil(AppProperties properties) {
        this.properties = properties;
    }

    /**
     * 生成 JWT 访问令牌。
     *
     * <p>流程：</p>
     * <ol>
     *   <li>构造 header：{@code {"alg":"HS256","typ":"JWT"}}。</li>
     *   <li>复制业务 claims 到 payload，并写入 iat（当前秒级时间戳）与 exp（当前时间 + 配置有效期）。</li>
     *   <li>对 header 与 payload 分别做无填充 Base64URL 编码。</li>
     *   <li>使用 HMAC-SHA256 对 {@code header.payload} 签名，得到最终三段式令牌。</li>
     * </ol>
     *
     * @param claims 令牌载荷中的业务声明（如 userId、username、tenantId、roleCode、dataScope 等）
     * @return 生成的 JWT 字符串
     * @throws BusinessException 生成过程出错时抛出，错误码 50002
     */
    public String createToken(Map<String, Object> claims) {
        try {
            // 1. 构造 JWT Header
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("alg", "HS256");
            header.put("typ", "JWT");
            // 2. 构造 JWT Payload，写入签发时间与过期时间
            Map<String, Object> payload = new LinkedHashMap<>(claims);
            long now = System.currentTimeMillis() / 1000;
            payload.put("iat", now);
            payload.put("exp", now + properties.getJwtExpireHours() * 3600L);
            // 3. Base64URL 编码 header 与 payload
            String h = base64Url(MAPPER.writeValueAsBytes(header));
            String p = base64Url(MAPPER.writeValueAsBytes(payload));
            // 4. 对 header.payload 做 HMAC-SHA256 签名
            String signature = sign(h + "." + p);
            return h + "." + p + "." + signature;
        } catch (Exception e) {
            throw new BusinessException(50002, "生成令牌失败：" + e.getMessage());
        }
    }

    /**
     * 解析并校验 JWT 令牌。
     *
     * <p>校验步骤：</p>
     * <ol>
     *   <li>令牌为空或按 "." 拆分后不是三段，返回 null。</li>
     *   <li>重新计算 {@code header.payload} 的签名，并与令牌第三段做常量时间比较，不一致返回 null。</li>
     *   <li>Base64URL 解码 payload 并解析为 Map。</li>
     *   <li>若存在 exp 且已早于当前秒级时间戳，判定过期并返回 null。</li>
     * </ol>
     *
     * <p>任何解析异常均视为无效令牌，返回 null，不向上抛出异常。</p>
     *
     * @param token JWT 令牌字符串
     * @return 校验通过时返回载荷 Map；无效、被篡改或已过期时返回 null
     */
    public Map<String, Object> parseToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            // 1. 拆分三段式 JWT
            String[] parts = token.split("\\.");
            if (parts.length != 3) {
                return null;
            }
            // 2. 重新计算签名并做常量时间比较，防止时序攻击
            String expected = sign(parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), parts[2].getBytes(StandardCharsets.UTF_8))) {
                return null;
            }
            // 3. 解码并解析 payload
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            Map<String, Object> payload = MAPPER.readValue(payloadBytes, new TypeReference<Map<String, Object>>() {
            });
            // 4. 校验过期时间 exp（秒级时间戳）
            Object exp = payload.get("exp");
            if (exp instanceof Number && ((Number) exp).longValue() < System.currentTimeMillis() / 1000) {
                return null;
            }
            return payload;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 计算字符串的 SHA-256 摘要，输出小写十六进制字符串。
     *
     * @param raw 原始字符串，为 null 时按空字符串处理
     * @return 64 位小写十六进制 SHA-256 哈希值
     * @throws BusinessException 算法不可用时抛出，错误码 50000
     */
    public static String sha256(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((raw == null ? "" : raw).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new BusinessException(50000, "哈希计算失败");
        }
    }

    /**
     * 使用配置的密钥对数据做 HMAC-SHA256 签名，并编码为无填充 Base64URL 字符串。
     *
     * @param data 待签名数据（JWT 的 {@code header.payload} 部分）
     * @return Base64URL 编码的签名字符串
     * @throws Exception 加密算法初始化或签名失败时抛出
     */
    private String sign(String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(properties.getJwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return base64Url(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 将字节数组编码为无填充的 Base64URL 字符串。
     *
     * @param bytes 待编码字节数组
     * @return Base64URL 编码字符串（不含 '=' 填充）
     */
    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
