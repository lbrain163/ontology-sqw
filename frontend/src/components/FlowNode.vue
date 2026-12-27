<template>
  <div class="wf-node" :class="[state?.className, { selected }]">
    <Handle type="target" :position="Position.Left" title="输入端口" />
    <NodeIcon :kind="data.kind" :size="34" />
    <div class="wf-node-body">
      <div class="wf-node-head">
        <span class="ellipsis" :title="data.label">{{ data.label || '未命名节点' }}</span>
      </div>
      <div class="wf-node-sub">
        <span class="ellipsis" :title="kindLabel">{{ kindLabel }}</span>
        <span v-if="state" class="wf-status">{{ state.label }}</span>
      </div>
    </div>
    <Handle type="source" :position="Position.Right" title="拖动到下一个节点的输入端口" />
  </div>
</template>

<script lang="ts">
export const nodeSize = { width: 160, height: 68 }
</script>

<script setup lang="ts">
import { computed } from 'vue'
import { Handle, Position } from '@vue-flow/core'
import NodeIcon, { nodeInfo } from './workbench/NodeIcon.vue'

const props = defineProps({
  id: { type: String, default: '' },
  data: { type: Object, default: () => ({}) },
  selected: { type: Boolean, default: false },
})

const states: Record<string, { className: string; label: string }> = {
  running: { className: 'running', label: '执行中' },
  completed: { className: 'done', label: '完成' },
  failed: { className: 'failed', label: '失败' },
}
const state = computed(() => states[props.data.status])
const kindLabel = computed(() => {
  const { kind, label, config } = props.data
  const type = nodeInfo[kind]?.label || kind || '其他节点'
  if (kind === 'ontology') return config?.mode === 'related' ? '关联查询' : config?.mode === 'sparql' ? 'SPARQL 查询' : '动态本体检索'
  if (kind === 'kb' && config?.topK) return '知识检索 · ' + config.topK + ' 条'
  return type === label ? config?.description || props.id : type
})
</script>

<style scoped>
.wf-node {
  display: flex;
  align-items: center;
  gap: 10px;
  width: v-bind("nodeSize.width + 'px'");
  height: v-bind("nodeSize.height + 'px'");
  padding: 0 10px;
  border: 1px solid #d7d8e8;
  border-radius: 13px;
  background: #fff;
  box-shadow: 0 2px 4px #20194708, 0 5px 14px #2019470a;
  transition: border-color .15s, box-shadow .15s;
}
.wf-node-body { flex: 1; min-width: 0 }
.wf-node-head { display: flex; font-size: 14px; font-weight: 650; line-height: 20px }
.wf-node-sub {
  display: flex;
  gap: 6px;
  margin-top: 3px;
  font-size: 11.5px;
  line-height: 16px;
  color: #697287;
}
.wf-node:hover { border-color: #ad99f7 }
.wf-node.running { --status-color: #246cd3; border-color: var(--blue) }
.wf-node.done { --status-color: #0b865b; border-color: var(--green) }
.wf-node.failed { --status-color: #cd3339; border-color: var(--red) }
.wf-status { flex: none; font-weight: 600; color: var(--status-color) }
.wf-node.selected {
  border-color: var(--primary);
  box-shadow: 0 0 0 1px var(--primary), 0 0 0 4px #7c5cfc20, 0 5px 14px #2019470d;
}
.wf-node :deep(.vue-flow__handle) {
  width: 10px;
  height: 10px;
  border: 2px solid #9882ed;
  border-radius: 50%;
  background: #fff;
}
.wf-node :deep(.vue-flow__handle-right) { background: var(--primary); border-color: white; box-shadow: 0 0 0 1px var(--primary) }
/* 放大可拖动区域，同时保持连线端点的位置。 */
.wf-node :deep(.vue-flow__handle::after) { content: ''; position: absolute; inset: -6px }
.wf-node :deep(.vue-flow__handle:hover),
.wf-node :deep(.vue-flow__handle.valid) {
  border-color: var(--primary);
  background: var(--primary);
  box-shadow: 0 0 0 5px #7c5cfc24;
}
</style>
