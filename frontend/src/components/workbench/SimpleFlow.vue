<template>
  <section class="simple">
    <template v-if="steps">
      <div class="stepper" aria-label="工作流执行顺序">
        <div v-for="(node,i) in steps" :key="node.id" class="step" :class="[node.data.kind,node.data.status]">
          <span>{{ i + 1 }}</span><strong :title="node.data.label">{{ node.data.label }}</strong>
        </div>
      </div>
      <div class="config">
        <section class="scope">
          <h3>本体查询范围 <small>已选 {{ selected.length }} / {{ relatedTypes.length }}</small></h3>
          <p>勾选可查询的对象，系统会沿图谱中的关联查找。</p>
          <div class="choices">
            <label v-for="item in relatedTypes" :key="item.code" :class="{ checked: selected.includes(item.code) }">
              <input v-model="selected" type="checkbox" :value="item.code" :aria-label="item.name" />
              <span><strong>{{ item.name }}</strong><small>{{ item.hint }}</small></span>
            </label>
          </div>
          <p class="tip" :class="{ warn: warning }">{{ warning || '只查备电设备时，取消「设备」并保留「备电设备」。' }}</p>
          <label class="limit">最多展示
            <input class="txt" type="number" :value="limit" aria-label="最多展示条数" min="1" max="50"
              @change="changeLimit($event)" /> 条结果
          </label>
        </section>
        <section class="examples">
          <h3>试问草稿</h3>
          <p>点击示例填入问题，发送后可继续追问。</p>
          <button v-for="q in questions" :key="q" :disabled="disabled" @click="$emit('try',q)">
            <span>{{ q }}</span><span aria-hidden="true">↗</span>
          </button>
          <p>回答来自当前图谱，可展开查看查询依据。图谱状态可能与现场不同。</p>
        </section>
      </div>
    </template>
    <template v-else>
      <h3>编排摘要 <small>{{ nodes.length }} 个节点 · {{ edges.length }} 条连线</small></h3>
      <p>该流程含有简易表单无法编辑的配置。可在这里试问，或进入专业编排修改节点和连线。</p>
      <div class="summary">
        <span v-for="node in nodes" :key="node.id">{{ node.data.label }}</span>
      </div>
      <button class="btn btn-ghost" @click="$emit('edit')">进入专业编排</button>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { relatedTypes, sampleQuestions, scopeWarning } from './template'

const props = defineProps<{ steps: any[] | null; nodes: any[]; edges: any[]; disabled: boolean }>()
const emit = defineEmits<{
  (e: 'try', question: string): void
  (e: 'edit'): void
  (e: 'update', change: { objectTypes?: string[]; limit?: number }): void
}>()
const selected = computed<string[]>({
  get: () => props.steps?.[1].data.config.objectTypes ?? [],
  set: objectTypes => emit('update', { objectTypes }),
})
const warning = computed(() => scopeWarning(selected.value))
const limit = computed(() => props.steps?.[1].data.config.limit || 20)
function changeLimit(event: Event) {
  const field = event.target as HTMLInputElement
  const count = Math.max(1, Math.min(50, Math.trunc(field.valueAsNumber) || 20))
  field.value = String(count)
  emit('update', { limit: count })
}
const questions = computed(() => {
  const has = (code: string) => selected.value.includes(code)
  const equipment = has('Device') || has('BackupPower')
  const examples = []
  if (has('Site') && has('Project')) examples.push(sampleQuestions[0])
  if (has('Site') && equipment) examples.push(sampleQuestions[1])
  if (has('Site') && has('Project') && equipment) examples.push(sampleQuestions[2])
  if (equipment) examples.push('BP-01 在线吗？')
  if (has('Site')) examples.push('哪些站点做备电业务？')
  if (has('Project')) examples.push('有哪些项目？')
  return examples.slice(0, 3)
})
</script>

<style scoped>
.simple { container-type:inline-size; padding:22px 24px 25px }
h3 { margin:0; font-size:15px; display:flex; align-items:center; gap:10px }
p, small { font-size:12px; color:var(--text-2); line-height:1.7; font-weight:400 }
p { margin:6px 0 15px }
.stepper { display:flex; align-items:center; gap:12px; margin-bottom:25px; border-bottom:1px solid var(--line); padding:0 4px 21px }
.step { flex:1; min-width:0; display:flex; align-items:center; gap:8px; font-size:13px }
.step strong { font-weight:550; max-width:10em; overflow:hidden; white-space:nowrap; text-overflow:ellipsis }
.step span { flex-shrink:0; width:26px; height:26px; border-radius:50%; line-height:26px; text-align:center; background:#edf0f6; color:var(--text-2); font-weight:600 }
.step.start span { background:#e5f7ef; color:#16815b }
.step.ontology span { background:#ddf7f6; color:#067f7f }
.step.llm span { background:var(--primary-soft); color:var(--primary-dark) }
.step.failed span { background:#ffeeee; color:var(--red) }
.step.running span { box-shadow:0 0 0 3px #d0c7ff }
.step:not(:last-child)::after { content:""; height:7px; flex:1; min-width:12px; background:#c1bcd8; clip-path:polygon(0 40%,calc(100% - 6px) 40%,calc(100% - 6px) 0,100% 50%,calc(100% - 6px) 100%,calc(100% - 6px) 60%,0 60%) }
.step:last-child { flex:0 1 auto }
.config { display:grid; grid-template-columns:minmax(0,1.35fr) minmax(260px,1fr); gap:32px }
.scope h3 small { margin-left:auto; font-size:12px }
.choices { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:10px }
.choices label { border-radius:10px; display:flex; gap:9px; align-items:start; border:1px solid var(--line); padding:14px 12px; cursor:pointer }
.choices label:hover, .choices label:focus-within { border-color:var(--primary) }
.choices label.checked { border-color:#cec4ff; background:#f8f6ff }
.choices input { accent-color:var(--primary); width:15px; height:15px; margin-top:2px; flex-shrink:0 }
.choices small { display:block; font-size:12px; margin-top:4px }
.tip { font-size:12px; margin:12px 0 }
.warn { color:#bb5508 }
.limit { display:flex; align-items:center; gap:7px; font-size:13px; color:var(--text-2) }
.limit input { width:65px }
.examples { border-left:1px solid var(--line); padding-left:28px }
.examples button { display:flex; gap:10px; justify-content:space-between; align-items:center; width:100%; cursor:pointer; border-radius:8px; border:1px solid var(--line); background:white; color:var(--text); padding:11px 12px; margin-bottom:10px; text-align:left; font-size:13px; line-height:1.45 }
.examples button:not(:disabled):hover { color:var(--primary); border-color:var(--primary) }
.examples button span:last-child { color:var(--primary); font-size:15px }
.examples button:disabled { opacity:.6; cursor:default }
.examples p:last-child { margin-top:14px; color:var(--text-2) }
.summary { display:flex; align-items:center; flex-wrap:wrap; gap:10px; margin:24px 0 }
.summary span { border:1px solid var(--line); border-radius:7px; padding:9px 11px; font-size:13px; background:#fafaff }
@container (max-width:780px) {
  .config { grid-template-columns:1fr; gap:20px }
  .examples { border-left:0; padding:18px 0 0; border-top:1px solid var(--line) }
  .examples button { width:auto; display:inline-flex; margin-right:8px; font-size:12px; padding:8px 10px }
  .examples p:last-child { margin-top:0 }
}
</style>
