package com.ontology.platform.config;

import com.ontology.platform.common.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

/** 公开演示的执行边界适用于所有角色及后台任务。自托管默认关闭。 */
@Component
public final class PublicSandbox {
    private static final Set<String> RUNTIME_CONNECTIONS = Set.of(
            "model_config", "model_configs", "embedding_config", "mcp_servers");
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
