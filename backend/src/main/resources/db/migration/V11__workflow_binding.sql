-- 同一工作流的发布请求在网络重试时只产生一个版本。空请求号兼容历史发布。
ALTER TABLE wf_version
  ADD COLUMN publish_request_id VARCHAR(96) CHARACTER SET ascii COLLATE ascii_bin DEFAULT NULL,
  ADD COLUMN published_agent_id BIGINT DEFAULT NULL,
  ADD UNIQUE KEY uk_wf_version_request (def_id, publish_request_id);

-- 重绑或升级时保留历史记录，但不把旧工作流上下文传给新的执行版本。
ALTER TABLE agent_message ADD COLUMN workflow_version_id BIGINT DEFAULT NULL;
ALTER TABLE biz_agent ADD INDEX idx_biz_agent_name (name);
