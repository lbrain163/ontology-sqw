<template>
  <span class="node-icon" aria-hidden="true" :style="{ width: size + 'px', height: size + 'px', color: info.color }">
    <component :is="info.icon" />
  </span>
</template>

<script lang="ts">
import { computed, type Component } from 'vue'
import {
  VideoPlay, Flag, Cpu, Reading, Share, Lightning, MagicStick,
  Guide, Tools, User, Link, Monitor, Coin, Box,
} from '@element-plus/icons-vue'

type NodeInfo = { label: string; icon: Component; color: string }

export const nodeInfo: Record<string, NodeInfo> = {
  start: { label: '开始节点', icon: VideoPlay, color: '#0b9266' },
  end: { label: '结束节点', icon: Flag, color: '#596984' },
  llm: { label: '大模型节点', icon: Cpu, color: '#7544e8' },
  kb: { label: '知识库检索', icon: Reading, color: '#236adc' },
  ontology: { label: '本体查询', icon: Share, color: '#00858a' },
  skill: { label: 'Skill 注入', icon: Lightning, color: '#14805f' },
  agent_auto: { label: '自主工具智能体', icon: MagicStick, color: '#9d42c0' },
  condition: { label: '条件分支', icon: Guide, color: '#cf4562' },
  tool: { label: '工具调用', icon: Tools, color: '#ba6a0b' },
  human: { label: '人工审核', icon: User, color: '#b55719' },
  http: { label: 'HTTP 请求', icon: Link, color: '#465ace' },
  code: { label: '代码节点', icon: Monitor, color: '#486588' },
  db: { label: '数据库节点', icon: Coin, color: '#486588' },
}
const fallback = { icon: Box, color: '#596984' }
</script>

<script setup lang="ts">
const props = withDefaults(defineProps<{ kind: string; size?: number }>(), { size: 24 })
const info = computed(() => nodeInfo[props.kind] ?? fallback)
</script>

<style scoped>
.node-icon {
  display: inline-grid;
  place-items: center;
  flex: none;
  border-radius: 27%;
  background: color-mix(in srgb, currentColor 10%, white);
}
.node-icon svg { width: 62%; height: 62% }
</style>
