-- The registered local catalog entries reference existing read-only connections.
-- No credentials or business records are duplicated here.
CREATE TABLE ont_auto_source (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL DEFAULT 'default',
  binding_id VARCHAR(16) NOT NULL,
  datasource_id BIGINT NOT NULL DEFAULT 0,
  enabled BOOLEAN NOT NULL DEFAULT FALSE,
  identity_pin CHAR(64) NOT NULL DEFAULT '',
  generation BIGINT NOT NULL DEFAULT 1,
  UNIQUE KEY source_binding (tenant_id,binding_id,datasource_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO ont_auto_source(binding_id,enabled) VALUES ('energy',TRUE),('pv',TRUE);

CREATE TABLE ont_auto_scope (
  scope_id CHAR(32) PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(32) NOT NULL,
  source_id BIGINT NOT NULL,
  scope_json LONGTEXT NOT NULL,
  expires_at DATETIME NOT NULL,
  KEY scope_expiry (expires_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE ont_auto_job (
  job_id CHAR(32) PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(32) NOT NULL,
  request_id VARCHAR(80) NOT NULL,
  scope_id CHAR(32) NOT NULL,
  state VARCHAR(16) NOT NULL,
  result_json LONGTEXT,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY submission (tenant_id,user_id,request_id),
  KEY job_scope (scope_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE ont_auto_review (
  review_id CHAR(32) PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(32) NOT NULL,
  source_id BIGINT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
