-- V8：为智能体消息与知识问答消息增加模型思考过程字段
-- 说明：部分模型（如 DeepSeek-R1）流式返回 reasoning_content / reasoning 字段，
-- 后端按 SSE reasoning 事件累积后落库，供对话界面折叠展示。

ALTER TABLE agent_message
    ADD COLUMN reasoning LONGTEXT NULL COMMENT '模型思考过程（流式聚合，部分模型返回）' AFTER content;

ALTER TABLE qa_message
    ADD COLUMN reasoning LONGTEXT NULL COMMENT '模型思考过程（流式聚合，部分模型返回）' AFTER content;
