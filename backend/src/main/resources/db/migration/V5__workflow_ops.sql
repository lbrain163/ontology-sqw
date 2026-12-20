-- ============================================================
-- 工作流调度、事件触发与容错配置
-- ============================================================

ALTER TABLE wf_def ADD COLUMN schedule_cron VARCHAR(64) DEFAULT '' COMMENT '定时调度 Cron 表达式';
ALTER TABLE wf_def ADD COLUMN schedule_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '是否启用定时调度';
ALTER TABLE wf_def ADD COLUMN schedule_inputs_json LONGTEXT COMMENT '定时调度默认输入 JSON';
ALTER TABLE wf_def ADD COLUMN next_run_at DATETIME DEFAULT NULL COMMENT '下次调度时间';
ALTER TABLE wf_def ADD COLUMN last_run_at DATETIME DEFAULT NULL COMMENT '上次调度时间';
ALTER TABLE wf_def ADD COLUMN event_key VARCHAR(128) DEFAULT '' COMMENT '事件触发标识';
ALTER TABLE wf_def ADD COLUMN event_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '是否启用事件触发';
ALTER TABLE wf_def ADD COLUMN max_retries INT NOT NULL DEFAULT 0 COMMENT '失败最大重试次数';
ALTER TABLE wf_def ADD COLUMN retry_interval_sec INT NOT NULL DEFAULT 5 COMMENT '重试间隔秒数';
ALTER TABLE wf_def ADD COLUMN timeout_sec INT NOT NULL DEFAULT 0 COMMENT '单次执行超时秒数，0 不限制';
ALTER TABLE wf_run ADD COLUMN retry_count INT DEFAULT 0 COMMENT '当前运行重试次数';
