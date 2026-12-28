<template>
  <div class="msg-bubble">
    <div v-if="message.skills?.length" class="row wrap mb8">
      <span v-for="sk in message.skills" :key="sk.name" class="tag" :title="sk.effect">{{ sk.name }}</span>
    </div>
    <details v-if="message.reasoning" class="reasoning-box" :open="message.streaming">
      <summary>思考过程</summary>
      <div class="reasoning-text">{{ message.reasoning }}</div>
    </details>
    <span v-if="message.role === 'user'">{{ message.content }}</span>
    <span v-else-if="message.content">
      <component v-for="(part, i) in message.content.split(/\*\*([^*\n]+)\*\*/g)" :key="i"
                 :is="i % 2 ? 'strong' : 'span'">{{ part }}</component>
    </span>
    <span v-if="message.streaming" class="muted">{{ message.content ? '▍' : '正在生成回答…' }}</span>
    <div v-if="message.error" class="chat-error">{{ message.error }}</div>
    <div v-if="message.stopped" class="muted">已停止生成</div>
    <details v-for="tc in evidence" :key="'evidence_' + tc.id" class="tool-call-card ontology-evidence">
      <summary>查询依据 · {{ tc.result.count }} 条记录</summary>
      <div v-for="(path, i) in tc.result.evidence" :key="i" class="evidence-path">{{ path }}</div>
    </details>
    <details v-if="workflowSteps.length" class="tool-call-card workflow-steps">
      <summary>工作流步骤 · {{ workflowSteps.length }} 个节点</summary>
      <div v-for="tc in workflowSteps" :key="tc.id" class="row-between">
        <span>{{ tc.displayName || tc.name }}</span>
        <span v-if="tc.error" class="chat-error">{{ tc.error }}</span>
        <span v-else-if="tc.result?.waitingApproval">{{ tc.result.message }}</span>
        <span v-else-if="tc.status === 'failed'" class="chat-error">失败</span>
        <span v-else-if="tc.status === 'completed'">已完成 · {{ tc.elapsedMs ?? tc.elapsed_ms ?? 0 }} ms</span>
        <span v-else>{{ message.streaming ? '执行中' : '已中断' }}</span>
      </div>
    </details>
    <div v-for="tc in otherTools" :key="tc.id || tc.name" class="tool-call-card">
      <div class="row-between">
        <b>{{ tc.displayName || tc.name }}</b>
        <span class="tag" :class="tc.status === 'completed' ? 'green' : tc.status === 'failed' ? 'red' : 'yellow'">
          {{ tc.status === 'completed' ? '已完成' : tc.status === 'failed' ? '失败' : message.streaming ? '执行中' : '已中断' }}
        </span>
      </div>
      <div v-if="tc.error" class="chat-error">{{ tc.error }}</div>
      <template v-else-if="tc.name === 'kb_search' && Array.isArray(tc.result?.hits)">
        <span v-if="!tc.result.hits.length" class="muted">未检索到相关知识片段</span>
        <details v-for="(hit, i) in tc.result.hits" :key="hit.chunkId || i">
          <summary>
            [{{ i + 1 }}] {{ hit.docName || '文档 #' + hit.docId }}
            <span v-if="hit.score != null" class="muted"> · 相似度 {{ Number(hit.score).toFixed(4) }}</span>
          </summary>
          <div>{{ hit.snippet || hit.content }}</div>
        </details>
      </template>
      <template v-else>
        <div class="muted">{{ tc.toolType === 'mcp' ? 'MCP' : '内置工具' }} {{ tc.server || '' }} {{ tc.elapsedMs || tc.elapsed_ms ? (tc.elapsedMs || tc.elapsed_ms) + ' ms' : '' }}</div>
        <div v-if="tc.arguments && Object.keys(tc.arguments).length">参数 {{ shortJson(tc.arguments) }}</div>
        <div v-if="tc.result">结果 {{ shortJson(tc.result) }}</div>
      </template>
    </div>
  </div>
  <MessageCopy v-if="!message.streaming && !message.pending" :role="message.role" :text="message.content" />
</template>

<script setup lang="ts">
import { computed } from 'vue'
import MessageCopy from './MessageCopy.vue'

const props = defineProps<{ message: any }>()
const calls = computed<any[]>(() => props.message.toolCalls || [])
const workflowSteps = computed(() => calls.value.filter(tc => tc.toolType === 'workflow'))
const evidence = computed(() => workflowSteps.value.filter(tc => tc.result?.mode === 'related'
  && Array.isArray(tc.result.evidence) && tc.result.evidence.length))
const otherTools = computed(() => calls.value.filter(tc => tc.toolType !== 'workflow'))

function shortJson(value: unknown) {
  const text = typeof value === 'string' ? value : JSON.stringify(value)
  return text.length > 220 ? text.slice(0, 220) + '…' : text
}
</script>

<style scoped>
summary {
  cursor: pointer;
  color: var(--primary);
}
.tool-call-card, .reasoning-box {
  margin-top: 8px;
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 7px 9px;
  background: #faf9ff;
  font-size: 12px;
  color: var(--text-2);
  white-space: normal;
  overflow-wrap: anywhere;
}
.ontology-evidence {
  background: #f0faf8;
  border-color: #ccebe5;
}
.ontology-evidence summary {
  color: #167565;
}
.evidence-path, .workflow-steps .row-between {
  padding: 6px 0 0;
  line-height: 1.6;
}
.reasoning-box {
  margin-bottom: 8px;
}
.reasoning-text {
  max-height: 240px;
  white-space: pre-wrap;
  overflow: auto;
}
.chat-error {
  color: var(--red);
}
</style>
