-- ============================================================
-- 二期 P1：智能体与工具运行时（会话持久化 / 工具调用 / Skills / MCP / 应用绑定）
-- ============================================================

CREATE TABLE IF NOT EXISTS agent_session (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  agent_type VARCHAR(16) NOT NULL DEFAULT 'biz',
  agent_id BIGINT NOT NULL DEFAULT 0,
  title VARCHAR(255) NOT NULL DEFAULT '新会话',
  user_id VARCHAR(64) DEFAULT '',
  tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
  model VARCHAR(128) DEFAULT '',
  config_json LONGTEXT,
  message_count INT NOT NULL DEFAULT 0,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX idx_session_agent (agent_type, agent_id),
  INDEX idx_session_user (tenant_id, user_id),
  INDEX idx_session_updated (updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS agent_message (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id BIGINT NOT NULL,
  role VARCHAR(16) NOT NULL,
  content LONGTEXT,
  tool_calls_json LONGTEXT,
  skills_json LONGTEXT,
  model VARCHAR(128) DEFAULT '',
  trace_id VARCHAR(64) DEFAULT '',
  error_msg VARCHAR(1024) DEFAULT '',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_agent_msg_session (session_id),
  INDEX idx_agent_msg_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS agent_tool_call (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id BIGINT NOT NULL DEFAULT 0,
  message_id BIGINT NOT NULL DEFAULT 0,
  agent_type VARCHAR(16) DEFAULT 'biz',
  agent_id BIGINT DEFAULT 0,
  tool_call_id VARCHAR(128) DEFAULT '',
  tool_name VARCHAR(128) NOT NULL,
  display_name VARCHAR(255) DEFAULT '',
  tool_type VARCHAR(32) DEFAULT 'builtin',
  server_name VARCHAR(128) DEFAULT '',
  arguments_json LONGTEXT,
  result_json LONGTEXT,
  status VARCHAR(32) DEFAULT 'running',
  elapsed_ms INT DEFAULT 0,
  error_msg VARCHAR(1024) DEFAULT '',
  trace_id VARCHAR(64) DEFAULT '',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX idx_tool_call_session (session_id),
  INDEX idx_tool_call_msg (message_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS agent_skill_hit (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  session_id BIGINT NOT NULL DEFAULT 0,
  message_id BIGINT NOT NULL DEFAULT 0,
  agent_type VARCHAR(16) DEFAULT 'biz',
  agent_id BIGINT DEFAULT 0,
  skill_id BIGINT DEFAULT 0,
  skill_name VARCHAR(128) DEFAULT '',
  trigger_cond VARCHAR(255) DEFAULT '',
  tools VARCHAR(512) DEFAULT '',
  effect VARCHAR(512) DEFAULT '',
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX idx_skill_hit_session (session_id),
  INDEX idx_skill_hit_msg (message_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 业务智能体绑定配置（留空表示使用全部已启用工具 / Skills / 知识空间）
ALTER TABLE biz_agent ADD COLUMN tools VARCHAR(512) DEFAULT NULL;
ALTER TABLE biz_agent ADD COLUMN skills VARCHAR(512) DEFAULT NULL;
ALTER TABLE biz_agent ADD COLUMN mcp_ids VARCHAR(255) DEFAULT NULL;
ALTER TABLE biz_agent ADD COLUMN space_ids VARCHAR(255) DEFAULT NULL;
ALTER TABLE biz_agent ADD COLUMN model VARCHAR(128) DEFAULT NULL;
ALTER TABLE biz_agent ADD COLUMN kb_top_k INT DEFAULT NULL;

-- MCP 真实协议探测结果
ALTER TABLE agent_mcp ADD COLUMN tools_json LONGTEXT;
ALTER TABLE agent_mcp ADD COLUMN last_test_at DATETIME DEFAULT NULL;
ALTER TABLE agent_mcp ADD COLUMN last_message VARCHAR(512) DEFAULT '';

-- 补齐知识检索工具，供智能体 Function Calling 映射使用
INSERT INTO agent_tool (name, category, description, connection, permission, quota, enabled)
SELECT '知识检索工具', '知识库', '检索能源运营知识库并返回相关片段与来源', 'pgvector 知识库', '只读', '5 条', 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM agent_tool WHERE name = '知识检索工具');
