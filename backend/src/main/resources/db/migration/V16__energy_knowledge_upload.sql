-- 门户暂存文件不进入 kb_doc、kb_chunk、向量索引或平台的批量发布流程。
-- 文件上限 5 MiB。原件和元数据同表，按租户和客户端一次性删除。
CREATE TABLE IF NOT EXISTS energy_knowledge_upload (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL,
  client_id CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  space_id BIGINT NOT NULL,
  name VARCHAR(180) NOT NULL,
  snippet VARCHAR(720) NOT NULL DEFAULT '',
  size_bytes INT UNSIGNED NOT NULL,
  content MEDIUMBLOB NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_energy_upload_scope (tenant_id, client_id, space_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
