-- ============================================================
-- 工作流编排发布为独立对话智能体应用
-- ============================================================

ALTER TABLE biz_agent ADD COLUMN workflow_def_id BIGINT DEFAULT NULL COMMENT '绑定的工作流定义 ID';
ALTER TABLE biz_agent ADD COLUMN workflow_version_id BIGINT DEFAULT NULL COMMENT '绑定的工作流发布版本 ID';
ALTER TABLE biz_agent ADD COLUMN workflow_version VARCHAR(32) DEFAULT NULL COMMENT '绑定的工作流版本号';
ALTER TABLE biz_agent ADD INDEX idx_biz_agent_wf (workflow_def_id);
