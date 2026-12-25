package com.ontology.platform.config;

import com.ontology.platform.common.BusinessException;
import com.ontology.platform.common.ContextUtil;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 公开演示的执行边界适用于所有角色及后台任务。自托管默认关闭。 */
@Component
public final class PublicSandbox {
    public static final String MANAGED_MODEL = "DeepSeek-Flash";
    private static final Set<String> RUNTIME_CONNECTIONS = Set.of(
            "model_config", "model_configs", "embedding_config", "mcp_servers", "managed_approved");
    private static final Set<String> PRIVATE_KEYS = Set.of(
            "modelconfig", "modelconfigs", "llmconfig", "embeddingconfig", "mcpservers", "managedapproved",
            "apikey", "accesskey", "secretkey", "secret", "password", "token", "accesstoken", "authorization",
            "headers", "endpoint", "connection", "conn", "tenantid");
    private final boolean enabled;

    @Value("${SQW_QA_MANAGED:false}")
    private boolean qaManaged;

    @Value("${SQW_QA_SAMPLE_SHA256:}")
    private String sampleSha256 = "";

    public PublicSandbox(@Value("${SQW_PUBLIC_SANDBOX:false}") boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean managedQa() {
        return enabled && qaManaged;
    }

    /** 在服务端构造的 AI 请求最外层声明许可和租户，不从对话正文、工作流变量或节点读取。 */
    public void authorizeManagedQa(Map<String, Object> payload) {
        if (managedQa()) {
            payload.put("managed_approved", true);
            payload.put("tenant_id", ContextUtil.tenantId());
        }
    }

    /** 托管模式下隔离嵌套的运行参数，保留原始定义供编辑，不能将连接凭据插入提示词或运行记录。 */
    public Map<String, Object> managedInputs(Map<String, Object> source) {
        if (!managedQa()) return source;
        Map<String, Object> clean = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            String name = key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
            if (!PRIVATE_KEYS.contains(name)) {
                clean.put(key, "model".equals(name) ? MANAGED_MODEL : cleanValue(value));
            }
        });
        return clean;
    }

    private Object cleanValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> nested = new LinkedHashMap<>();
            map.forEach((key, item) -> nested.put(String.valueOf(key), item));
            return managedInputs(nested);
        }
        if (value instanceof List<?> list) return list.stream().map(this::cleanValue).toList();
        return value;
    }

    /** 只信任运维复核的原始文件字节，文件名、文档 ID 和上传参数均不能代替内容校验。 */
    public boolean approvedQaSample(byte[] bytes) {
        if (!managedQa() || sampleSha256.isBlank()) {
            return false;
        }
        try {
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            for (String allowed : sampleSha256.split(",")) {
                if (digest.equalsIgnoreCase(allowed.trim())) {
                    return true;
                }
            }
            return false;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public void requireCustomConnection() {
        if (enabled) {
            throw new BusinessException(40310, "公开演示环境支持保存配置和使用示例数据，不连接自定义服务或读取服务器文件", 403);
        }
    }

    /** 不透传用户指定的运行时连接，也不回显历史运行参数中的连接凭证。 */
    public void removeRuntimeConnections(Map<String, Object> inputs) {
        if (enabled) {
            inputs.keySet().removeAll(RUNTIME_CONNECTIONS);
        }
    }
}
