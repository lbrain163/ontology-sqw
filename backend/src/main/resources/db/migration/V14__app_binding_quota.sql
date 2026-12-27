-- 本体应用交付层增强：应用级调用配额与分钟限流。
-- 绑定业务智能体/工作流版本继续保存在 app_def.config_json 中（agentId 或 workflowDefId + workflowVersionId），
-- 这两个字段用于在应用层统一执行配额与限流（0 表示不限制），无需改动既有应用数据结构。
ALTER TABLE app_def
  ADD COLUMN quota_limit INT NOT NULL DEFAULT 0 COMMENT '应用累计调用配额，0 表示不限' AFTER config_json,
  ADD COLUMN rate_limit_per_min INT NOT NULL DEFAULT 0 COMMENT '应用每分钟调用上限，0 表示不限' AFTER quota_limit;
