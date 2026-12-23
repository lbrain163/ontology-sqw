<template>
  <div>
    <div class="row-between wrap">
      <h3>{{ yaml ? '复核 YAML 文件' : '整库已有结果' }} <span class="tag">只读</span></h3>
      <button class="btn btn-sm" @click="emit('back')">返回选表</button>
    </div>
    <p>{{ source.name }} · {{ source.database }} · {{ yaml ? '已登记的光伏目录' : '整库快照' }}</p>
    <p>本次查看不调用模型，也不更改草稿或发布版本。</p>
    <template v-if="yaml">
      <label class="fs13">选择 NVIDIA 导出文件（.yaml 或 .yml，最大 2 MiB）
        <input type="file" accept=".yaml,.yml" :disabled="busy" @change="upload" />
      </label>
      <p>{{ fileName }}</p>
    </template>
    <p v-if="busy" role="status">正在核对来源和结构…</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="result && !busy">
      <p>{{ result.message || (!result.report ? '该来源尚无可查看的结果。' : '') }}</p>
      <template v-if="result.report">
        <p>{{ result.source }} · {{ completed }}</p>
        <template v-if="report.terms.length || report.links.length">
          <p v-for="note in report.notes" :key="note" class="remark">{{ note }}</p>
          <div class="row wrap">
            <button class="btn btn-sm" :aria-pressed="!links" @click="links=false">术语与字段 · {{ report.terms.length }}</button>
            <button class="btn btn-sm" :aria-pressed="links" @click="links=true">候选关联 · {{ report.links.length }}</button>
            <input v-model="search" type="search" aria-label="检索报告" class="txt grow" placeholder="搜索术语、字段或关联" />
          </div>
          <div class="report" tabindex="0">
            <template v-if="links">
              <p v-if="!report.links.length">未识别出候选关联，实际业务关联仍需核对。</p>
              <p v-else-if="!visibleLinks.length">没有匹配的关联。</p>
              <template v-else>
                <p>请核对关联方向和基数。</p>
                <details v-for="(line,n) in visibleLinks" :key="line + n">
                  <summary>{{ line.match(/（(.+)）$/)?.[1] || '候选关联 ' + (n + 1) }} · 查看字段</summary>
                  <code>{{ line }}</code>
                </details>
              </template>
            </template>
            <template v-else>
              <p v-if="!visibleTerms.length">没有匹配的术语或字段。</p>
              <details v-for="term in visibleTerms" :key="term.heading" :open="!!search && visibleTerms.length === 1">
                <summary>{{ term.heading.split('  ')[0] }} <span class="tag gray">{{ term.fields.length }} 个属性</span></summary>
                <code>{{ term.heading }}</code>
                <table v-if="term.fields.length">
                  <thead><tr><th>属性</th><th>来源字段</th></tr></thead>
                  <tbody><tr v-for="(row,i) in term.fields" :key="i">
                    <td>{{ row[0] }}</td><td><code>{{ row[1] }}</code></td>
                  </tr></tbody>
                </table>
              </details>
            </template>
          </div>
        </template>
        <details>
          <summary>查看核对依据和报告原文</summary>
          <pre tabindex="0">{{ result.report }}</pre>
        </details>
      </template>
    </template>
  </div>
</template>
<script setup lang="ts">
import { computed, ref, onMounted, onBeforeUnmount } from 'vue'
import { api, type Report, type Source } from './model'
import { http } from '../../utils/http'
const props = defineProps<{ source: Source, yaml: boolean }>()
const emit = defineEmits(['back'])
const busy = ref(false)
const error = ref('')
const fileName = ref('')
const result = ref<Report>()
const root = api + '/sources/' + props.source.sourceId
const search = ref('')
const links = ref(false)
const completed = computed(() => {
  const when = result.value?.completed
  return !when ? '未记录完成时间' : Number.isNaN(Date.parse(when)) ? when : new Date(when).toLocaleString('zh-CN')
})
// This index only helps navigate a plain-text report. Keep the original available for any format.
const report = computed(() => {
  const lines = (result.value?.report || '').split(/\r?\n/)
  const start = lines.indexOf('术语与字段来源')
  const end = lines.indexOf('候选关联（方向和基数待核对）')
  const terms: { heading:string, fields:string[][] }[] = []
  const edges: string[] = []
  const notes: string[] = []
  if (start !== -1 && end > start) {
    notes.push(...lines.slice(1,start).filter(Boolean))
    for (const line of lines.slice(start+1,end)) {
      if (line.startsWith('  ') && terms.length) terms[terms.length-1].fields.push(line.trim().split(' ← '))
      else if (line.trim()) terms.push({heading:line, fields:[]})
    }
    for (const line of lines.slice(end+1)) {
      if (line.includes(' → ')) edges.push(line)
      else if (line.trim()) notes.push(line)
    }
  }
  return { terms, links:edges, notes }
})
const contains = (line:string) => line.toLowerCase().includes(search.value.trim().toLowerCase())
const visibleLinks = computed(() => report.value.links.filter(contains))
const visibleTerms = computed(() => report.value.terms.filter(t => contains(t.heading) || t.fields.some(row => row.some(contains))))
let timer: number
let disposed = false
async function load(request: Promise<Report>) {
  error.value = ''
  busy.value = true
  try {
    const response = await request
    if (disposed) return
    if (response.reviewId && ['queued', 'running'].includes(response.state)) {
      timer = window.setTimeout(() => load(http.get(api + '/reviews/' + encodeURIComponent(response.reviewId))), 1800)
      return
    }
    result.value = response
  } catch (e) {
    error.value = e.message
  }
  busy.value = false
}
function upload(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  fileName.value = file.name
  search.value = ''
  links.value = false
  result.value = undefined
  if (!/\.ya?ml$/i.test(file.name) || !file.size || file.size > 2097152) {
    error.value = '请选择非空的 .yaml 或 .yml 文件，大小不超过 2 MiB。'
    return
  }
  const data = new FormData()
  data.append('file', file)
  load(http.upload(root + '/reviews', data))
}
onMounted(() => { if (!props.yaml) load(http.get(root + '/existing')) })
onBeforeUnmount(() => { disposed = true; window.clearTimeout(timer) })
</script>
<style scoped>
pre { white-space: pre-wrap; max-height: 46vh; overflow: auto; padding: 12px; background: #fafafe; font-size: 12px }
input[type=file] { display: block; margin-top: 10px; max-width: 100% }
.report { border: 1px solid var(--line); border-radius: 8px; max-height: 36vh; overflow: auto; margin: 10px 0 }
.report details + details { border-top: 1px solid var(--line) }
.report summary, .report > p, .report details > code { display: block; padding: 8px 10px }
.report summary { display: list-item; color: var(--text) }
.report details[open] summary { background: #f7f5ff; color: var(--primary-dark) }
.report summary span { float: right }
.remark { color: #92500d; background: #fff9ee; border-radius: 7px; padding: 8px }
</style>
