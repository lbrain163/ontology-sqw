-- ============================================================
-- Phase 2：Skill 匹配优化（优先级 / 阈值 / 命中分数与证据落库）
-- ============================================================

-- Skill 级配置：排序优先级（同分时高优先级优先）与最低命中分（NULL 表示使用全局默认 1.2）
ALTER TABLE agent_skill ADD COLUMN priority INT NOT NULL DEFAULT 0;
ALTER TABLE agent_skill ADD COLUMN min_score DECIMAL(4,2) DEFAULT NULL;

-- Skill 命中记录：保存命中分数与可解释证据（JSON 数组，如 [{"type":"keyword","term":"告警",...}]）
ALTER TABLE agent_skill_hit ADD COLUMN score DECIMAL(6,3) DEFAULT NULL;
ALTER TABLE agent_skill_hit ADD COLUMN matched_by TEXT;
