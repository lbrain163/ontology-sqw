<template>
  <el-drawer v-model="opened" append-to-body size="min(570px, 92vw)" class="trial-drawer"
    title="试问草稿" @opened="focusInput">
    <template #header>
      <div class="trial-header">
        <strong>试问草稿</strong>
        <span class="ellipsis">{{ title }}</span>
        <button class="btn btn-sm" :disabled="busy || !turns.length" @click="$emit('reset')">新对话</button>
      </div>
    </template>
    <div class="trial">
      <section ref="feed" class="turns" aria-live="polite" aria-label="试问记录">
        <div v-if="!turns.length" class="intro">
          <h3>用当前草稿试问</h3>
          <p>仅用于工作台调试，保留运行记录。发布前不会影响智能体的正式对话。</p>
          <p>将按当前编排执行所有可达节点。若需传入更多变量，请使用高级输入。</p>
        </div>
        <article v-for="(turn,idx) in turns" :key="idx" class="turn">
          <div class="trial-message trial-question">
            <p class="question">{{ turn.question }}</p>
            <MessageCopy role="user" :text="turn.question" />
          </div>
          <div class="trial-message">
            <AgentBubble :message="turn" />
          </div>
          <details v-for="(item,i) in turn.sources" :key="i">
            <summary>查询依据 · {{ statuses[item.status] || '本体查询' }}
              <span v-if="item.status === 'ok'"> · {{ item.count }} 条</span>
            </summary>
            <p v-for="(line,j) in item.evidence" :key="j">{{ line }}</p>
            <p v-if="!item.evidence?.length">{{ item.answer || '本轮没有可展示的关联记录。' }}</p>
          </details>
          <details v-if="turn.logs?.length" class="trace">
            <summary>查看运行日志</summary>
            <div v-for="(line,i) in turn.logs" :key="i" :class="line.type">{{ line.text }}</div>
          </details>
        </article>
      </section>
      <footer>
        <ManagedNotice :model="model" scene="workflow" />
        <textarea ref="input" v-model="draft" aria-label="试问内容" rows="3" class="txt" maxlength="2000"
          placeholder="输入问题，Enter 发送，Shift + Enter 换行" @keydown="onKey" />
        <div class="row-between">
          <button class="btn btn-sm" :disabled="busy" @click="$emit('advanced')">高级输入（JSON）</button>
          <button v-if="busy" class="btn" @click="$emit('stop')">停止接收</button>
          <button v-else class="btn btn-primary" :disabled="!draft.trim() || model === null" @click="submit">发送试问</button>
        </div>
      </footer>
    </div>
  </el-drawer>
</template>

<script setup lang="ts">
import { ref, watch, nextTick } from 'vue'
import AgentBubble from '../AgentBubble.vue'
import MessageCopy from '../MessageCopy.vue'
import ManagedNotice from '../ManagedNotice.vue'

const opened = defineModel<boolean>({ required: true })
const draft = defineModel<string>('draft', { required: true })
const props = defineProps<{ title: string; busy: boolean; turns: any[]; model: string | null }>()
const emit = defineEmits<{
  (e: 'send', question: string): void
  (e: 'stop' | 'reset' | 'advanced'): void
}>()
const statuses: Record<string, string> = { ok: '已匹配', empty: '未查到', clarify: '需补充信息', unsupported: '超出范围' }
const feed = ref<HTMLElement | null>(null)
const input = ref<HTMLTextAreaElement | null>(null)
function scroll() {
  if (feed.value) feed.value.scrollTop = feed.value.scrollHeight
}
function focusInput() {
  input.value?.focus()
  scroll()
}
watch(() => [props.turns.length, props.turns[props.turns.length - 1]?.content, props.busy], () => nextTick(scroll))
function submit() {
  if (props.busy || props.model === null || !draft.value.trim()) return
  emit('send', draft.value.trim())
}
function onKey(e: KeyboardEvent) {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing && e.keyCode !== 229) {
    e.preventDefault()
    submit()
  }
}
</script>

<style scoped>
:global(.trial-drawer .el-drawer__header) { padding:18px; margin:0; border-bottom:1px solid var(--line) }
:global(.trial-drawer .el-drawer__body) { padding:0; overflow:hidden }
.trial-header { display:flex; gap:12px; align-items:center; min-width:0; margin-right:12px }
.trial-header strong { font-size:16px; flex-shrink:0; color:var(--text) }
.trial-header span { flex:1; font-size:13px; color:var(--text-2) }
.trial { height:100%; display:flex; flex-direction:column; color:var(--text) }
.turns { flex:1; overflow:auto; padding:0 20px 20px; overflow-wrap:anywhere }
.intro { display:flex; flex-direction:column; gap:12px; align-items:start; margin:40px 8px }
.intro h3 { font-size:17px }
.intro p { font-size:13px; line-height:1.7; color:var(--text-2) }
.turn { padding:22px 0; border-bottom:1px solid var(--line) }
.trial-message { display:flex; align-items:flex-start; gap:6px }
.trial-question { flex-direction:row-reverse }
.question { white-space:pre-wrap; padding:9px 14px; line-height:1.65; max-width:90%; background:var(--primary-soft); color:#5425b2; border-radius:12px 12px 2px 12px }
.trial-message :deep(.msg-bubble) { min-width:0; white-space:pre-wrap; max-width:none; padding:12px 2px; border:none; line-height:1.75 }
details { margin-top:4px; padding:8px 11px; border-radius:8px; font-size:12px; line-height:1.8; background:#f3faf8 }
details p { margin-top:4px }
summary { color:#067468; cursor:pointer }
.trace { background:#f7f7fb; max-height:245px; overflow:auto }
.trace summary { color:var(--text-2) }
.trace div { white-space:pre-wrap; font-family:monospace }
.err { color:var(--red) }
footer { background:#fdfcff; padding:14px 18px 20px; border-top:1px solid var(--line) }
footer textarea { resize:none; font-size:14px; margin-bottom:10px }
</style>
