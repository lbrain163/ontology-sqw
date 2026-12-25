-- 自建 HTTP 工具扩展字段（P1-01 / P1-08 / T10 / T22）。
-- 说明：
-- 1. 原有 agent_tool 表的 name/category/description/connection/permission/quota/enabled 继续保留，
--    内置登记类工具 tool_type 默认 'BUILTIN'，行为与升级前完全一致；
-- 2. tool_type='HTTP' 表示自建 HTTP 工具：由 endpoint_url / http_method / headers_json / body_template /
--    params_schema / auth_type / auth_value / timeout_ms 描述请求，工作流 tool 节点（tool:<id>）
--    与智能体 Function Calling 都会真实发起请求；
-- 3. headers_json、body_template、params_schema 中的 {{变量}} 在执行时按上下文（question、节点参数等）渲染；
-- 4. auth_value 仅用于 Bearer / API Key 鉴权，接口列表不回显，更新时留空表示保留原值。
ALTER TABLE agent_tool
  ADD COLUMN tool_type VARCHAR(16) NOT NULL DEFAULT 'BUILTIN',
  ADD COLUMN endpoint_url VARCHAR(512) DEFAULT '',
  ADD COLUMN http_method VARCHAR(8) NOT NULL DEFAULT 'GET',
  ADD COLUMN headers_json TEXT NULL,
  ADD COLUMN body_template TEXT NULL,
  ADD COLUMN params_schema TEXT NULL,
  ADD COLUMN auth_type VARCHAR(16) NOT NULL DEFAULT 'none',
  ADD COLUMN auth_value VARCHAR(512) DEFAULT '',
  ADD COLUMN timeout_ms INT NOT NULL DEFAULT 10000;
