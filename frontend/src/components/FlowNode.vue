<!--
  工作流节点组件（基于 Vue Flow）
  用于在 Agent 工作流画布中渲染单个节点：左侧输入连接点、右侧输出连接点，
  根据节点类型（kind）展示对应颜色/图标/中文名称，并根据执行状态高亮样式。
-->
<template>
  <div class="wf-node" :class="statusClass">
    <!-- 左侧目标连接点（接收上游连线） -->
    <Handle type="target" :position="Position.Left" />
    <!-- 节点标题区：类型图标 + 节点名称 -->
    <div class="wf-node-head">
      <span class="palette-icon" :style="{ background: color, width: '20px', height: '20px', flexBasis: '20px', fontSize: '10px', borderRadius: '6px' }">{{ icon }}</span>
      <span class="ellipsis" style="max-width: 150px">{{ data.label || '未命名节点' }}</span>
    </div>
    <!-- 节点副标题：节点类型中文名 + 执行状态（如有） -->
    <div class="wf-node-sub">{{ kindLabel }}<span v-if="data.status"> · {{ statusText }}</span></div>
    <!-- 右侧源连接点（发出到下游连线） -->
    <Handle type="source" :position="Position.Right" />
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Handle, Position } from '@vue-flow/core'

/**
 * 组件入参
 * - id：节点唯一标识（Vue Flow 注入）
 * - data：节点业务数据，包含 label（名称）、kind（节点类型）、status（执行状态：running/completed/failed）
 * - selected：节点是否被选中（Vue Flow 注入）
 */
const props = defineProps({
  id: { type: String, default: '' },
  data: { type: Object, default: () => ({}) },
  selected: { type: Boolean, default: false },
})

/**
 * 节点类型元数据映射表：
 * 键为节点 kind，值为对应主题色、图标文字与中文类型名称。
 */
const meta: Record<string, { color: string; icon: string; label: string }> = {
  start: { color: '#22A06B', icon: '始', label: '开始节点' },
  end: { color: '#8A94A6', icon: '终', label: '结束节点' },
  llm: { color: '#7C5CFC', icon: 'LLM', label: '大模型节点' },
  kb: { color: '#2E7CF6', icon: '知', label: '知识库检索' },
  ontology: { color: '#0EA5A5', icon: '本', label: '本体查询' },
  skill: { color: '#22A06B', icon: '技', label: 'Skill 注入' },
  agent_auto: { color: '#B87516', icon: '智', label: '自主工具智能体' },
  tool: { color: '#F2A93B', icon: '工', label: '工具调用' },
  condition: { color: '#E5484D', icon: '判', label: '条件分支' },
  human: { color: '#B87516', icon: '审', label: '人工审核' },
  http: { color: '#5B7CFA', icon: 'HTTP', label: 'HTTP 请求' },
  code: { color: '#64748B', icon: '代', label: '代码节点' },
  db: { color: '#64748B', icon: '库', label: '数据库节点' },
}

/** 当前节点类型对应的元数据，未识别的 kind 默认回退为大模型节点 */
const info = computed(() => meta[props.data.kind] || meta.llm)
/** 当前节点主题色 */
const color = computed(() => info.value.color)
/** 当前节点图标文字 */
const icon = computed(() => info.value.icon)
/** 当前节点中文类型名 */
const kindLabel = computed(() => info.value.label)
/**
 * 节点状态样式类集合：
 * selected=选中、running=执行中、done=已完成、failed=执行失败
 */
const statusClass = computed(() => {
  const s = props.data.status
  return {
    selected: props.selected,
    running: s === 'running',
    done: s === 'completed',
    failed: s === 'failed',
  }
})
/** 执行状态中文文案，未知状态返回空串 */
const statusText = computed(() => {
  const s = props.data.status
  if (s === 'running') return '执行中'
  if (s === 'completed') return '完成'
  if (s === 'failed') return '失败'
  return ''
})
</script>
