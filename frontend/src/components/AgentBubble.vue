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
    <div v-for="tc in message.toolCalls" :key="tc.id || tc.name" class="tool-call-card">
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
</template>

<script setup lang="ts">
defineProps<{ message: any }>()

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
