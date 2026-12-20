-- 建库与探针表（业务表结构由 backend Flyway 迁移管理）
CREATE DATABASE IF NOT EXISTS ontology DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE ontology;

CREATE TABLE IF NOT EXISTS health_probe (
  id INT PRIMARY KEY,
  note VARCHAR(64) NOT NULL,
  created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO health_probe (id, note) VALUES (1, 'mysql-ready');
