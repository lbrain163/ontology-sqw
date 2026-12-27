<template>
  <section class="ao" aria-label="从数据源建模">
    <div v-if="jobId">
      <div class="row-between wrap">
        <div class="row wrap">
          <h3>{{ reviewing ? '审核建模建议' : job?.state === 'failed' ? '建模未完成' : '建模进度' }}</h3>
          <span v-if="scope" class="fs13 text-2">{{ scope.sourceName }} · {{ scope.tables.length }} 张表 · {{ scope.fieldCount }} 个字段</span>
          <span v-if="job?.state === 'partial'" class="tag yellow">部分结果待核对</span>
        </div>
        <button class="btn btn-sm" :disabled="busy" @click="back">返回选表</button>
      </div>
      <p v-for="warning in job?.warnings" :key="warning" role="alert">{{ warning }}</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <div v-if="!reviewing" class="progress">
        <p role="status">{{ job?.stage || (job?.state === 'failed' ? '本次未能生成可审核的建议。' : error ? '进度暂不可用' : '正在查询任务进度…') }}</p>
        <progress v-if="!error && job?.state !== 'failed'" aria-label="建模进行中"></progress>
        <div class="row wrap">
          <button v-if="job?.state === 'failed'" class="btn btn-primary" @click="back">重新确认范围并重试</button>
          <button v-else class="btn" :disabled="busy" @click="poll()">刷新进度</button>
        </div>
      </div>
      <ReviewCandidates v-else :key="reviewKey" :job="job" :objects="objects" :relations="relations" :versions="versions"
        :busy="busy" @rematch="poll(true)" @saved="emit('saved')" />
    </div>
    <div v-else class="pick">
      <div class="sources">
        <div class="row-between wrap">
          <h3>选择数据源</h3>
          <router-link :to="{ path: '/data-modeling', query: { tab: 'ds' } }">管理数据源</router-link>
        </div>
        <p>MySQL · 仅显示授权范围</p>
        <button v-for="s in sources" :key="s.sourceId" class="choice" :aria-pressed="s.sourceId === source?.sourceId"
          :disabled="busy || !usable(s)" @click="select(s)">
          <span class="radio"></span>
          <span>
            <b>{{ s.name }}</b><small>{{ s.database }}</small>
            <small>{{ usable(s) ? s.tableCount + ' 张表 · ' + s.fieldCount + ' 个字段' : unavailable(s) }}</small>
          </span>
        </button>
        <button v-if="usable(source) && source.canImport" class="btn" :disabled="busy" @click="report = 'yaml'">复核 YAML 文件</button>
      </div>
      <ReportPreview v-if="report" :key="report" :source="source" :yaml="report === 'yaml'" @back="report = ''" />
      <div v-else>
        <div class="row-between wrap">
          <div class="row wrap"><h3>选择业务表</h3><code>{{ source?.database }}</code></div>
          <button v-if="usable(source) && source.canReview" class="link" :disabled="busy" @click="report = 'existing'">查看整库已有结果 →</button>
        </div>
        <p v-if="error && !confirm" role="alert">{{ error }}</p>
        <template v-if="tables.length">
          <p>已授权 {{ tables.length }} 张业务表。仅分析勾选表的结构和字段说明，不读取业务明细。</p>
          <div class="row">
            <input type="search" v-model="query" aria-label="搜索表或字段" class="txt grow" placeholder="搜索表名或字段，如 站点、station_code" />
            <button class="btn" :aria-pressed="only" :disabled="!selected.length" @click="only = !only">{{ only ? '显示全部' : '只看已选 (' + selected.length + ')' }}</button>
          </div>
          <div class="catalog">
            <table v-if="filtered.length">
              <thead><tr><th>业务表 · {{ filtered.length }}</th><th>表名</th><th>字段</th></tr></thead>
              <tbody>
                <tr v-for="t in filtered" :key="t.tableId" :class="{ selected: selected.includes(t.tableId) }">
                  <td><label class="row"><input type="checkbox" v-model="selected" :value="t.tableId" :disabled="busy" />{{ t.label || t.name }}</label></td>
                  <td><code>{{ t.name }}</code></td>
                  <td><button class="link" :aria-label="'查看' + (t.label || t.name) + '的字段'" @click="fields = t">{{ t.columns.length }} 个</button></td>
                </tr>
              </tbody>
            </table>
            <div v-else class="empty">没有找到对应的业务表。<button class="link" @click="query = ''; only = false">清除筛选</button></div>
          </div>
          <div class="row-between wrap">
            <div class="row fs13">已选 <b>{{ selected.length }}</b> 张表 · <b>{{ count }}</b> 个字段
              <button v-if="selected.length" class="link" :disabled="busy" @click="selected = []">清空选择</button>
            </div>
            <button class="btn btn-primary" :disabled="busy || !selected.length" @click="check">确认建模范围 →</button>
          </div>
          <p>{{ !selected.length ? '至少勾选一张业务表。点击字段数量可以查看字段名。' : selected.length === 1 ? '单表仅生成对象和属性建议。要分析表间关系，请再选一张表。' : '只分析所选表之间的关系。搜索不会改变已选范围。' }}</p>
        </template>
        <div v-else-if="busy" role="status" class="empty">正在核对数据源和授权范围…</div>
        <div v-else class="progress">
          <p v-if="!error">{{ source ? unavailable(source) : '暂无可用来源。请到「数据建模与 ABox」的数据源接入核对连接和授权。' }}</p>
          <button class="btn" @click="reload()">重新检查</button>
        </div>
      </div>
    </div>
    <Modal :model-value="!!fields" title="查看授权字段" @update:model-value="fields = undefined">
      <FieldList v-if="fields" :tables="[fields]" />
    </Modal>
    <Modal v-if="scope && confirm" :model-value="true" title="确认建模范围" @update:model-value="!busy && (confirm = false)">
      <div class="ao">
        <div class="row-between wrap"><b>{{ scope.sourceName }} · {{ scope.database }}</b><span>{{ scope.tables.length }} 张表 · {{ scope.fieldCount }} 个字段</span></div>
        <p>展开各表核对授权字段、类型和说明。</p>
        <FieldList :tables="scope.tables" />
        <div class="disclosure">
          <b>NVIDIA Auto Ontology</b>　<span class="tag">使用外部模型</span>
          <p>{{ scope.models.chat }}（MiniMax）生成建议，{{ scope.models.embed }}（硅基流动）按需比较字段含义。</p>
          <p>仅发送所选表名、授权字段名、类型和已审核说明。<strong>不发送业务记录、样本值或连接凭据。</strong></p>
        </div>
        <p>本次生成{{ scope.tables.length === 1 ? '对象和属性' : '对象、属性及表间关系' }}建议，由你审核后选择加入草稿。</p>
        <p v-if="error" role="alert">{{ error }}</p>
      </div>
      <template #footer>
        <button class="btn" :disabled="busy" @click="confirm = false">返回选表</button>
        <button class="btn btn-primary" :disabled="busy" @click="start">{{ busy ? '正在提交…' : '开始建模' }}</button>
      </template>
    </Modal>
  </section>
</template>

<script setup lang="ts">
import { computed, ref, onMounted, onBeforeUnmount, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '../../stores/auth'
import { http } from '../../utils/http'
import { api, usable, unavailable, requestId, pendingSelection, type Selection, type Catalog, type Job, type Source, type Table, type Scope, type ExistingObject, type ExistingRelation } from './model'
import Modal from '../Modal.vue'
import FieldList from './FieldList.vue'
import ReportPreview from './ReportPreview.vue'
import ReviewCandidates from './ReviewCandidates.vue'

const props = defineProps<{ objects: ExistingObject[], relations: ExistingRelation[], versions: { version: string, status?: string }[], rematchId?: string }>()
const emit = defineEmits(['saved'])
const route = useRoute()
const router = useRouter()
const sources = ref<Source[]>([])
const source = ref<Source>()
const tables = ref<Table[]>([])
const selected = ref<string[]>([])
const fields = ref<Table>()
const query = ref('')
const only = ref(false)
const report = ref('')
const busy = ref(false)
const error = ref('')
const confirm = ref(false)
const scope = ref<Scope>()
const job = ref<Job>()
const legacy = route.query.tab === 'pv-m1'
const jobId = ref(props.rematchId || (!legacy && String(route.query.jobId || '')) || '')
const user = useAuthStore().user
onBeforeRouteLeave(to => {
  pendingSelection.delete(user)
  if (['datasource', 'data-modeling'].includes(String(to.name)) && !jobId.value && usable(source.value)) {
    const {sourceId, revision} = source.value
    pendingSelection.set(user, {sourceId, revision, tableIds:[...selected.value]})
  }
})
const reviewing = computed(() => ['ready','partial'].includes(job.value?.state) && !!job.value?.candidates)
const reviewKey = ref(0)
const count = computed(() => tables.value.reduce((sum, t) => sum + (selected.value.includes(t.tableId) ? t.columns.length : 0), 0))
const filtered = computed(() => {
  const key = query.value.trim().toLowerCase()
  return tables.value.filter(t => (!only.value || selected.value.includes(t.tableId)) &&
    [t.label, t.name, ...t.columns.flatMap(c => [c.name, c.description])].join(' ').toLowerCase().includes(key))
})
watch(selected, value => { if (!value.length) only.value = false })
let timer: number
let disposed = false
let request = ''
function remember() {
  // 保留当前页面路径（本体建模内嵌或数据建模与 ABox 页面），只更新建模相关查询参数
  if (!disposed && ['ontology', 'datasource', 'data-modeling'].includes(String(route.name))) router.replace({ path: route.path, query: {
    tab: 'ai', mode: 'source', sourceId: source.value?.sourceId ?? scope.value?.sourceId, jobId: jobId.value || undefined,
  } })
}
async function reload(previous?: Selection) {
  busy.value = true
  error.value = ''
  tables.value = []
  selected.value = []
  const pv = route.query.tab === 'pv-m1'
  const id = !pv && (source.value?.sourceId || Number(route.query.sourceId) || previous?.sourceId)
  source.value = undefined
  sources.value = []
  try {
    sources.value = await http.get(api + '/sources')
    const target = id ? sources.value.find(s => s.sourceId === id)
      : pv ? sources.value.find(s => s.bindingId === 'pv') : sources.value.find(usable)
    if (target) await select(target, previous)
    else if (pv || id) error.value = (pv ? '光伏示例' : '该来源') + '当前不可用，请核对连接和授权。'
  } catch (e) {
    error.value = e.message
  } finally { busy.value = false }
}
async function select(s: Source, previous?: Selection) {
  const keep = s.sourceId === source.value?.sourceId && tables.value.length > 0
  report.value = ''
  if (keep) return
  source.value = s
  remember()
  only.value = false
  query.value = ''
  selected.value = []
  tables.value = []
  error.value = ''
  if (!usable(s)) return
  busy.value = true
  try {
    const catalog = await http.get<Catalog>(api + '/sources/' + s.sourceId + '/tables')
    if (catalog.revision !== s.revision) throw new Error('本次范围已变化，请重新检查。')
    tables.value = catalog.tables
    if (previous?.sourceId === s.sourceId && previous.revision === s.revision) {
      selected.value = previous.tableIds.filter(id => tables.value.some(t => t.tableId === id))
    }
  } catch (e) {
    error.value = e.message
  } finally { busy.value = false }
}
function invalidate(message: string) {
  confirm.value = false
  tables.value = []
  selected.value = []
  error.value = '本次范围已变化，请重新加载并核对。' + message
}
async function check() {
  if (busy.value || !selected.value.length) return
  busy.value = true
  error.value = ''
  const { sourceId, revision } = source.value
  try {
    const result = await http.post<Scope>(api + '/scopes', { sourceId, revision, tableIds: selected.value })
    if (result.revision !== revision || result.sourceId !== sourceId || result.fieldCount !== count.value ||
      result.tables.length !== selected.value.length || result.tables.some(t => !selected.value.includes(t.tableId))) {
      return invalidate('')
    }
    scope.value = result
    request = requestId()
    confirm.value = true
  } catch (e) {
    if (e.code === 42909 || e.status === 403) invalidate(e.message)
    else error.value = e.message
  } finally { busy.value = false }
}
async function start() {
  if (busy.value) return
  if (Date.parse(scope.value.expiresAt) <= Date.now()) return invalidate('确认已过期。')
  busy.value = true
  error.value = ''
  try {
    const result = await http.post(api + '/jobs', { scopeId: scope.value.scopeId, requestId: request })
    jobId.value = result.jobId
    confirm.value = false
    remember()
  } catch (e) {
    if (e.code === 42909 || e.status === 403) invalidate(e.message)
    else error.value = e.message
    return
  } finally { busy.value = false }
  await poll()
}
async function poll(rematch = false) {
  if (busy.value || disposed) return
  window.clearTimeout(timer)
  error.value = ''
  busy.value = true
  try {
    const path = api + '/jobs/' + encodeURIComponent(jobId.value)
    const result: Job = rematch ? await http.post(path + '/rematch') : await http.get(path)
    if (disposed) return
    job.value = result
    scope.value = result.scope
    if (rematch) reviewKey.value++
    if (['queued', 'running'].includes(result.state)) timer = window.setTimeout(() => poll(), 2000)
  } catch (e) {
    error.value = e.message
  } finally { busy.value = false }
}
async function back() {
  window.clearTimeout(timer)
  jobId.value = ''
  job.value = undefined
  const previous = scope.value
  scope.value = undefined
  report.value = ''
  await reload(previous && {
    sourceId:previous.sourceId,
    revision:previous.revision,
    tableIds:previous.tables.map(t => t.tableId),
  })
  remember()
}
onMounted(() => {
  const previous = pendingSelection.get(user)
  pendingSelection.delete(user)
  if (jobId.value) poll(!!props.rematchId)
  else reload(legacy ? undefined : previous)
})
onBeforeUnmount(() => {
  // 同一页面切换页签也会卸载本组件，卸载前保存已选范围，回到 AI 建模/数据源页签时不丢失勾选
  if (!jobId.value && usable(source.value)) {
    const {sourceId, revision} = source.value
    pendingSelection.set(user, {sourceId, revision, tableIds:[...selected.value]})
  }
  disposed = true
  window.clearTimeout(timer)
})
</script>

<style scoped>
.pick { display: grid; grid-template-columns: minmax(220px, 28%) minmax(0,1fr); gap: 20px }
.sources { border-right: 1px solid var(--line); padding-right: 20px }
.choice { width: 100%; margin-bottom: 10px }
.choice .radio { align-self: flex-start; margin-top: 3px }
.catalog { max-height: clamp(180px,30vh,360px); overflow: auto; border-radius: 9px; border: 1px solid var(--line); margin: 10px 0 14px }
.catalog td { padding: 7px 10px; overflow-wrap: anywhere }
.catalog th { position: sticky; top: 0; color: var(--text-2) }
.catalog td:first-child { width: 34% }
.catalog :is(td,th):last-child { text-align: right; white-space: nowrap }
.progress { padding: 28px 12px; display: grid; justify-items: center; gap: 14px }
progress { accent-color: var(--primary) }
.disclosure { padding: 12px; background: #f7f5ff; margin-top: 12px; border-radius: 10px }
.disclosure p:last-child { margin: 0 }
@media(max-width:740px) {
  .pick { display: block }
  .sources { border: 0; padding: 0; margin-bottom: 15px }
  .catalog td, .catalog th { padding: 6px 5px }
  .catalog code { font-size: 10.5px }
}
</style>
