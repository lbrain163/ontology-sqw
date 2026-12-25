<template>
  <div v-if="model" class="managed-notice">
    <b>MiniMax · {{ model }}</b>
    <span v-if="scene === 'workflow'">模型处理节点提示和上下文，知识检索问题交由硅基流动处理。</span>
    <span v-else-if="scene === 'judge'">模型处理设备名称、公开图谱、规则摘要和知识片段。硅基流动处理检索问题。</span>
    <span v-else>模型处理问题、最近 6 条有效历史、角色与技能提示和命中片段。硅基流动处理检索问题。</span>
    请仅提交公开示例。
  </div>
</template>

<script setup lang="ts">
defineProps<{ model: string | null; scene?: 'workflow' | 'judge' }>()
</script>

<style scoped>
.managed-notice {
  margin-bottom: 8px;
  color: var(--text-2);
  font-size: 12px;
  line-height: 1.6;
}
.managed-notice b {
  margin-right: 8px;
  color: var(--primary);
}
</style>
