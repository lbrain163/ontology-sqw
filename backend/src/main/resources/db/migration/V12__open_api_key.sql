-- 对外暴露用的 API Key 表（P0-02 / T05）。
-- 说明：
-- 1. 仅保存密钥的 SHA-256 摘要与前缀，明文只在创建时返回一次，列表与日志不回显明文；
-- 2. tenant_id 与智能体 / 应用所在租户一致，开放网关鉴权成功后把请求上下文切换到该租户；
-- 3. 绑定关系分三种：agent（业务智能体）、app（智能体应用）、workflow（按事件标识触发工作流）；
--    其中 workflow 类型把事件标识放在 target_key，target_id 固定为 0。
CREATE TABLE IF NOT EXISTS app_api_key (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
  name VARCHAR(128) NOT NULL,
  key_prefix VARCHAR(24) NOT NULL DEFAULT '',
  key_hash CHAR(64) NOT NULL,
  target_type VARCHAR(16) NOT NULL DEFAULT 'agent',
  target_id BIGINT NOT NULL DEFAULT 0,
  target_key VARCHAR(128) NOT NULL DEFAULT '',
  enabled TINYINT NOT NULL DEFAULT 1,
  expires_at DATETIME DEFAULT NULL,
  last_used_at DATETIME DEFAULT NULL,
  call_count BIGINT NOT NULL DEFAULT 0,
  created_by VARCHAR(64) DEFAULT '',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY uk_app_api_key_hash (key_hash),
  KEY idx_app_api_key_tenant (tenant_id, target_type, target_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
