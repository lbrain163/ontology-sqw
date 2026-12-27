-- 数据源生成 ABox 关系能力：
-- 1) 同步日志补充关系边数量；
-- 2) 新增关系映射表，配置源表字段到本体关系的映射；
-- 3) 同步任务支持绑定多个字段映射；
-- 4) 记录每个同步任务生成的节点与关系边，便于下次同步做差量清理。

ALTER TABLE ds_sync_log ADD COLUMN edges_count INT NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS ds_relation_mapping (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    datasource_id BIGINT NULL,
    relation_key VARCHAR(64) NOT NULL,
    subject_mapping_id BIGINT NOT NULL,
    subject_column VARCHAR(128) NOT NULL,
    object_mapping_id BIGINT NOT NULL,
    object_column VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT '启用',
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    INDEX idx_ds_relation_ds (datasource_id),
    INDEX idx_ds_relation_key (relation_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ds_sync_task_mapping (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id BIGINT NOT NULL,
    mapping_id BIGINT NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_ds_task_mapping (task_id, mapping_id),
    INDEX idx_ds_task_mapping_task (task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ds_sync_node (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id BIGINT NOT NULL,
    mapping_id BIGINT NOT NULL,
    node_id VARCHAR(255) NOT NULL,
    props_json LONGTEXT NULL,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_ds_sync_node (task_id, node_id),
    INDEX idx_ds_sync_node_mapping (mapping_id),
    INDEX idx_ds_sync_node_node (node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ds_sync_edge (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    task_id BIGINT NOT NULL,
    relation_mapping_id BIGINT NULL,
    relation_key VARCHAR(64) NOT NULL,
    source_node_id VARCHAR(255) NOT NULL,
    target_node_id VARCHAR(255) NOT NULL,
    edge_hash CHAR(64) NOT NULL,
    created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_ds_sync_edge (task_id, edge_hash),
    INDEX idx_ds_sync_edge_rel (relation_mapping_id),
    INDEX idx_ds_sync_edge_nodes (source_node_id, target_node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
