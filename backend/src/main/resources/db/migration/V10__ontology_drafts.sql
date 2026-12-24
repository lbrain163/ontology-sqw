-- The existing ontology and both schema graphs are shared across requests.
CREATE TABLE ont_auto_lock (
  id TINYINT PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO ont_auto_lock (id) VALUES (1);

-- No source data, credentials or connection settings. The task holds only the
-- reviewed schema and candidates. The corresponding ont_version has no snapshot until published.
CREATE TABLE ont_auto_draft (
  version_id BIGINT PRIMARY KEY,
  tenant_id VARCHAR(64) NOT NULL,
  user_id VARCHAR(32) NOT NULL,
  request_id VARCHAR(80) NOT NULL,
  request_hash CHAR(64) NOT NULL,
  job_id CHAR(32) NOT NULL,
  task_json LONGTEXT NOT NULL,
  base_json LONGTEXT NOT NULL,
  decisions_json LONGTEXT NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY draft_request (tenant_id,user_id,request_id),
  FOREIGN KEY (version_id) REFERENCES ont_version(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Commit intent before contacting Fuseki. Pending operations survive process
-- death, including loss of an HTTP response after the remote commit.
CREATE TABLE ont_auto_operation (
  operation_id CHAR(32) PRIMARY KEY,
  version_id BIGINT NOT NULL,
  operation_type VARCHAR(16) NOT NULL,
  base_revision CHAR(64) NOT NULL,
  target_revision CHAR(64) NOT NULL,
  state VARCHAR(16) NOT NULL,
  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  KEY pending_operation (state,version_id),
  FOREIGN KEY (version_id) REFERENCES ont_version(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
