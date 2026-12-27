<template>
  <div v-if="!items.length" class="empty">本次没有可审核的建议，请核对来源字段后重试。</div>
  <div v-else-if="saved" class="saved">
    <h3>{{ isDraft ? '已加入草稿' : '已保存到版本' }} {{ version }} <span class="tag green">{{ isDraft ? '尚未发布' : savedStatus }}</span></h3>
    <p>本次共 {{ total }} 项改动。{{ isDraft ? '现有对象和已发布版本保持不变。' : '可在版本管理中核对当前生效版本。' }}</p>
    <ChangeList :changes="saved" :objects="objects" />
    <div class="row wrap" style="margin-top: 12px">
      <button class="btn btn-primary" @click="emit('saved')">查看版本管理</button>
      <router-link class="btn" :to="{ path: '/data-modeling', query: { tab: 'map' } }">去配置 ABox 实例 →</router-link>
    </div>
    <p class="fs12 muted" style="margin-top: 8px">下一步：先在版本管理发布该 TBox 版本，再回到「数据建模与 ABox」配置字段映射并同步 ABox 实例。</p>
  </div>
  <template v-else>
    <div class="audit">
      <nav aria-label="建议列表">
        <p>对象与属性 · {{ items.length }}</p>
        <button v-for="item in items" :key="item.candidateId" :aria-pressed="focus === item.candidateId" @click="focus = item.candidateId">
          <span><b>{{ item.original }}</b><small>{{ label(item.table) }}</small></span>
          <span class="tag" :class="item.action === 'pending' ? 'yellow' : item.action === 'skip' ? 'gray' : ''">{{ status(item) }}</span>
        </button>
        <p>对象关系 · {{ edges.length }}</p>
        <button v-for="edge in edges" :key="edge.candidateId" :aria-pressed="focus === edge.candidateId" @click="focus = edge.candidateId">
          <span><b>{{ edge.original }}</b><small>{{ name(edge.subjectId) }} → {{ name(edge.objectId) }}</small></span>
          <span class="tag" :class="{gray: !edge.include}">{{ edge.include ? '已选' : !connected(edge) ? '待确认对象' : similar(edge).length ? '相似关系' : '待核对' }}</span>
        </button>
      </nav>
      <section class="inspector" :key="focus">
        <template v-if="o">
          <div class="row-between wrap">
            <h3>{{ o.original }} <span class="tag">{{ status(o) }}</span></h3>
            <details><summary>查看来源和依据</summary>
              <p>{{ o.table }} · {{ o.code }} · {{ o.evidence || '依据待核对' }}</p>
              <p v-for="reason in match?.reasons" :key="reason">{{ reason }}</p>
            </details>
          </div>
          <p v-if="o.description">{{ o.description }}</p>
          <div class="row wrap">
            <label for="target">匹配对象</label>
            <select id="target" v-model="o.targetCode" @change="decide(o, 'pending')">
              <option value="">请选择现有对象</option>
              <option v-for="target in targets" :key="target.code" :value="target.code">
                {{ target.name }}{{ target.parent ? ' · 父类 ' + target.parent : '' }}{{ target.match ? ' · 建议核对' : '' }}
              </option>
            </select>
          </div>
          <template v-if="o.action === 'pending'">
            <p v-if="!match">没有明确的匹配依据。可手动选择已有对象，或核对后新建。</p>
            <p v-else>{{ reasons || '请核对候选对象与现有定义的业务含义。' }}</p>
            <div v-if="o.targetCode" class="compare">
              <div><b>来源 · {{ label(o.table) }}</b><p>{{ o.attrs.map(a => a.original).join('、') || '没有属性建议' }}</p></div>
              <div><b>现有对象 · {{ name(o.candidateId, true) }}</b><p>{{ existing.map(a => a.name).join('、') || '暂无属性' }}</p></div>
            </div>
            <details v-if="match?.differences?.length" class="caution" :key="o.targetCode">
              <summary>有 {{ match.differences.length }} 项差异待核对{{ notable ? ' · ' + notable : '' }}</summary>
              <ul><li v-for="difference in match.differences" :key="difference">{{ translate(difference) }}</li></ul>
            </details>
          </template>
          <div class="row wrap actions">
            <button v-if="o.action !== 'reuse'" class="btn btn-primary" :disabled="!o.targetCode" @click="decide(o, 'reuse')">
              确认复用{{ o.targetCode ? '「' + name(o.candidateId, true) + '」' : '' }}
            </button>
            <button v-if="o.action !== 'create'" class="btn" @click="decide(o, 'create')">{{ o.targetCode ? '改名新建' : '新建对象' }}</button>
            <button v-if="o.action !== 'skip'" class="link" @click="decide(o, 'skip')">暂不采用</button>
            <button v-if="o.action !== 'pending'" class="link" @click="decide(o, 'pending')">重新核对</button>
          </div>
          <div v-if="o.action === 'create'" class="row wrap">
            <label>对象名称 <input v-model.trim="o.name" class="txt" aria-label="新对象名称" maxlength="50" @input="clearLinks(o.candidateId)" /></label>
            <label>对象标识 <input v-model.trim="o.code" class="txt" aria-label="新对象标识" maxlength="64" @input="clearLinks(o.candidateId)" /></label>
          </div>
          <details v-if="o.action === 'reuse'">
            <summary>保留「{{ name(o.candidateId) }}」全部 {{ existing.length }} 个已有属性，只补充勾选项</summary>
            <p v-for="a in existing" :key="a.attrKey">{{ a.name }} · {{ types[a.baseType] || a.baseType }} · {{ a.attrKey }}</p>
          </details>
          <p v-if="o.action === 'skip'">该对象、属性及依赖它的关系不会加入草稿。</p>
          <template v-if="confirmed(o)">
            <div class="row-between wrap attr-head"><b>审核属性建议</b><button class="link" @click="fields = true">查看来源字段</button></div>
            <div v-if="o.attrs.length" class="attr-list">
              <div class="attr heading"><span></span><span>属性名称</span><span>数据类型</span><span>来源与标识</span></div>
              <div v-for="a in o.attrs" :key="a.candidateId" :class="{ picked:a.include }">
                <div class="attr">
                  <input type="checkbox" v-model="a.include" :aria-label="'加入 ' + a.original" :disabled="!!conflict(a)" />
                  <input class="txt" :aria-label="a.original + ' 属性名称'" v-model.trim="a.name" maxlength="50" @input="a.include = false" />
                  <select :aria-label="a.original + ' 数据类型'" v-model="a.baseType">
                    <option v-for="(text,key) in types" :key="key" :value="key">{{ text }}</option>
                  </select>
                  <button class="link" :aria-expanded="a.open" @click="a.open = !a.open">{{ a.open ? '收起' : '查看依据' }}</button>
                </div>
                <div v-if="a.open" class="detail">
                  <code>{{ a.table }}.{{ a.column }}</code> · {{ a.evidence || '依据待核对' }}
                  <label>属性标识 <input class="txt" v-model.trim="a.attrKey" maxlength="64" @input="a.include = false" /></label>
                </div>
                <p v-if="conflict(a)" class="conflict">{{ conflict(a) }}</p>
              </div>
            </div>
            <p v-else>本次没有可补充的属性。</p>
          </template>
        </template>
        <template v-else-if="r">
          <h3>核对「{{ r.original }}」的关联方向</h3>
          <div class="pair">{{ name(r.subjectId) }} → {{ r.name }} → {{ name(r.objectId) }}　{{ r.cardinality }}</div>
          <details open>
            <summary>核对来源字段和依据</summary>
            <code>{{ r.table }}.{{ r.column }} → {{ r.targetTable }}.{{ r.targetColumn }}</code>
            <p>{{ r.evidence || '关联依据待核对。' }}</p>
          </details>
          <div v-if="!connected(r)">
            <p class="caution">请先确认两端对象，才能将这条关系加入草稿。</p>
            <button class="btn btn-sm" v-for="id in [r.subjectId, r.objectId].filter(id => !confirmed(byId(id)))" :key="id" @click="focus = id">核对「{{ name(id) }}」</button>
          </div>
          <template v-else>
            <div class="row wrap">
              <label>关系名称 <input class="txt" v-model.trim="r.name" maxlength="50" @input="r.include = false" /></label>
              <label>关系基数 <select v-model="r.cardinality">
                <option v-for="c in ['1:1','1:N','N:1','N:N']" :key="c">{{ c }}</option>
              </select></label>
            </div>
            <label class="row mt8">关系标识 <input class="txt" v-model.trim="r.relationKey" maxlength="64" @input="r.include = false" /></label>
            <template v-if="similar(r).length">
              <p class="caution" v-for="old in similar(r)" :key="old.relationKey">
                {{ old.subject === code(r.subjectId) ? '同向' : '反向' }}关系已存在 · {{ typeName(old.subject) }} → {{ old.name }} → {{ typeName(old.object) }}。若含义确有不同，请改名并说明区别。
              </p>
              <label class="row">区别说明 <input v-model.trim="r.reason" class="txt grow" maxlength="160" @input="r.include = false" /></label>
            </template>
            <p v-if="edgeIssue(r)" class="caution">{{ edgeIssue(r) }}</p>
            <label class="row mt12"><input type="checkbox" :disabled="!r.include && !!edgeIssue(r)" v-model="r.include" />
              {{ similar(r).length ? '已确认含义不同，作为新关系加入草稿' : '将这条关系加入草稿' }}
            </label>
          </template>
        </template>
      </section>
    </div>
    <p v-if="!edges.length">{{ job.scope.tables.length === 1 ? '单表建模仅生成对象和属性建议。' : '本次未识别出表间关系，实际业务关联仍需核对。' }}</p>
    <div class="row-between wrap mt12">
      <div>
        新增对象 <b>{{ created }}</b>　补充属性 <b>{{ plan.attributes.length }}</b>　新增关系 <b>{{ plan.relations.length }}</b>
        <p v-if="problem" role="alert">{{ problem }}</p>
        <p v-else>只加入勾选的改动。重新匹配会清空已有选择。</p>
      </div>
      <div class="row">
        <button class="btn" :disabled="busy || saving" @click="emit('rematch')">重新匹配</button>
        <button class="btn btn-primary" :disabled="!total || !!problem || busy" @click="show = true">核对草稿改动 →</button>
      </div>
    </div>
    <Modal v-model="fields" title="来源字段"><FieldList v-if="o" :tables="job.scope.tables.filter(t => t.name === o.table)" /></Modal>
    <Modal :model-value="show" title="确认加入本体草稿" @update:model-value="!saving && (show = false)">
      <div class="ao">
        <label class="row">新草稿版本 <input v-model.trim="version" class="txt" :disabled="saving" placeholder="填写新版本号，如 V1.6" maxlength="32" /></label>
        <p>{{ job.scope.sourceName }} · 本次共 {{ total }} 项改动。加入草稿不会发布版本。</p>
        <ChangeList :changes="plan" :objects="objects" />
        <p v-if="problem || versionIssue || error" role="alert">{{ problem || versionIssue || error }}</p>
      </div>
      <template #footer>
        <button class="btn" :disabled="saving" @click="show = false">继续审核</button>
        <button class="btn btn-primary" :disabled="saving || !version || !total || !!problem || !!versionIssue" @click="save">{{ saving ? '保存中…' : '加入草稿' }}</button>
      </template>
    </Modal>
  </template>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { http } from '../../utils/http'
import ChangeList from './ChangeList.vue'
import FieldList from './FieldList.vue'
import Modal from '../Modal.vue'
import { api, requestId, types, type Job, type Decisions, type ExistingObject, type ExistingRelation } from './model'
const props = defineProps<{ job: Job, objects: ExistingObject[], relations: ExistingRelation[], versions: {version:string, status?:string}[], busy: boolean }>()
const emit = defineEmits(['saved', 'rematch'])
const candidates = props.job.candidates
const items = ref(candidates.objects.map(x => ({
  ...x, action:'pending', original:x.name, targetCode:x.matches?.[0]?.code || '',
  attrs:candidates.attributes.filter(a => a.ownerId === x.candidateId).map(a => ({ ...a, original:a.name, include:false, open:false })),
})))
const edges = ref(candidates.relations.map(r => ({ ...r, original:r.name, include:false, reason:'' })))
type Item = typeof items.value[number]
type Attr = Item['attrs'][number]
type Edge = typeof edges.value[number]
const focus = ref(items.value[0]?.candidateId)
const fields = ref(false)
const byId = (id: string) => items.value.find(x => x.candidateId === id)
const o = computed(() => byId(focus.value))
const r = computed(() => edges.value.find(x => x.candidateId === focus.value))
const match = computed(() => o.value.matches?.find(t => t.code === o.value.targetCode))
const translate = (line: string) => line?.replace(/\b(?:String|Integer|Number|Decimal|Boolean|DateTime|Date|Enum)\b/g, t => types[t])
const reasons = computed(() => translate(match.value?.reasons?.filter(reason => !reason.includes('标识')).slice(0,3).join('。')))
const notable = computed(() => {
  const differences = match.value?.differences || []
  return translate(differences.find(d => d.includes('类型不同')) || differences.find(d => !d.includes('标识')))
})
const targets = computed(() => [
  ...(o.value.matches || []).map(t => ({ ...t, match:true })),
  ...props.objects.filter(t => !o.value.matches?.some(m => m.code === t.code)).map(t => ({ code:t.code, name:t.cn, parent:t.parent, match:false })),
])
const existing = computed(() => match.value?.attributes ||
  (props.objects.find(x => x.code === o.value.targetCode)?.attrs || []).map(a => ({ name:a.name, attrKey:a.key, baseType:a.type })))
function label(table: string) { return props.job.scope.tables.find(t => t.name === table)?.label || '来源表' }
function typeName(code: string) { return props.objects.find(x => x.code === code)?.cn || code }
function name(id: string, target = false) {
  const item = byId(id)
  if (!item) return '待核对'
  return item.action === 'reuse' || target ? item.matches?.find(t => t.code === item.targetCode)?.name || typeName(item.targetCode) : item.name
}
function code(id: string) {
  const item = byId(id)
  return item?.action === 'reuse' ? item.targetCode : item?.code
}
function confirmed(item: Item) { return item?.action === 'create' || item?.action === 'reuse' }
function connected(edge: Pick<Edge, 'subjectId' | 'objectId'>) { return confirmed(byId(edge.subjectId)) && confirmed(byId(edge.objectId)) }
function status(item: Item) {
  const n = item.attrs.filter(a => a.include).length
  return item.action === 'skip' ? '暂不采用' : item.action === 'pending' ? '待确认'
    : item.action === 'create' ? '新增对象' : n ? '补充 ' + n + ' 项' : '已复用'
}
function clearLinks(id: string) {
  for (const edge of edges.value) if ([edge.subjectId, edge.objectId].includes(id)) {
    edge.include = false
    edge.reason = ''
  }
}
function decide(item: Item, action: string) {
  item.action = action
  item.attrs.forEach(a => { a.include = false })
  clearLinks(item.candidateId)
}
const norm = (text: string) => text?.normalize('NFKC').toLowerCase().replace(/[_\s-]/g, '')
const keyValid = (text: string) => /^[a-zA-Z][a-zA-Z0-9_]{0,63}$/.test(text)
function conflict(a: Attr) {
  if (!a.name || !keyValid(a.attrKey)) return '请核对属性名称和英文标识。'
  if (o.value.action === 'reuse') {
    const old = existing.value.find(t => norm(t.attrKey) === norm(a.attrKey) || norm(t.name) === norm(a.name))
    if (old) return '已有属性「' + old.name + '」保持不变。若含义不同，请修改建议的名称和标识。'
  }
  return ''
}
function similar(edge: Edge) {
  const a = code(edge.subjectId), b = code(edge.objectId)
  // The server checks additions in candidate order, including earlier choices in this draft.
  const previous = edges.value.slice(0, edges.value.indexOf(edge)).filter(x => x.include).map(x => ({
    subject:code(x.subjectId), object:code(x.objectId), name:x.name, relationKey:x.relationKey,
  }))
  return [...props.relations, ...previous].filter(t => (t.subject === a && t.object === b) || (t.subject === b && t.object === a))
}
function edgeIssue(edge: Edge) {
  if (code(edge.subjectId) === code(edge.objectId)) return '关系两端不能复用同一个对象。'
  if (!edge.name || !keyValid(edge.relationKey)) return '请核对关系名称和英文标识。'
  if (props.relations.some(t => norm(t.relationKey) === norm(edge.relationKey) || [norm(t.name), norm(t.rev)].includes(norm(edge.name))))
    return '关系名称、反向名称或标识已存在，请核对含义，避免重复创建。'
  if (similar(edge).length && (norm(edge.name) === norm(edge.original) || !edge.reason)) return '请先修改建议的关系名称并填写区别说明。'
  return ''
}
// Only send references that are required to apply the explicitly selected additions.
const plan = computed<Decisions>(() => {
  const changes: Decisions = { objects:[], attributes:[], relations:[] }
  const used = new Set<string>()
  for (const { candidateId,subjectId,objectId,relationKey,name,cardinality,reason,include } of edges.value) if (include && connected({subjectId,objectId})) {
    changes.relations.push({ candidateId,subjectId,objectId,relationKey,name,cardinality,reason })
    used.add(subjectId)
    used.add(objectId)
  }
  for (const item of items.value.filter(confirmed)) {
    const { candidateId, code, name, targetCode } = item
    for (const a of item.attrs.filter(a => a.include)) {
      used.add(candidateId)
      changes.attributes.push({ candidateId:a.candidateId, ownerId:candidateId, attrKey:a.attrKey, name:a.name, baseType:a.baseType })
    }
    if (item.action === 'create') changes.objects.push({ candidateId, action:'create', code, name })
    else if (used.has(candidateId)) changes.objects.push({ candidateId, action:'reuse', targetCode })
  }
  return changes
})
const created = computed(() => plan.value.objects.filter(x => x.action === 'create').length)
const total = computed(() => created.value + plan.value.attributes.length + plan.value.relations.length)
function duplicates(values: string[]) { return new Set(values.map(norm)).size !== values.length }
const problem = computed(() => {
  const active = items.value.filter(confirmed)
  const added = active.filter(x => x.action === 'create')
  if (added.some(x => !x.name || !keyValid(x.code))) return '请填写新对象名称和标识，标识须以字母开头，仅含英文、数字或下划线。'
  if (duplicates(added.map(x => x.code)) || duplicates(added.map(x => x.name)) ||
      added.some(item => props.objects.some(t => norm(t.code) === norm(item.code) || norm(t.cn) === norm(item.name)))) return '对象名称、标识或复用目标重复，请重新核对。'
  for (const target of new Set(active.map(item => code(item.candidateId)))) {
    const attrs = plan.value.attributes.filter(a => code(a.ownerId) === target)
    if (duplicates(attrs.map(a => a.name)) || duplicates(attrs.map(a => a.attrKey))) return '「' + typeName(target) + '」属性名称或标识重复。'
  }
  const selected = edges.value.filter(x => x.include)
  if (duplicates(selected.map(x => x.name)) || duplicates(selected.map(x => x.relationKey)) || selected.some(edgeIssue)) return '关系名称或标识冲突，请重新核对。'
  return ''
})
const version = ref('')
const show = ref(false)
const saving = ref(false)
const error = ref('')
const saved = ref<Decisions>()
const savedStatus = computed(() => props.versions.find(v => v.version === version.value)?.status || '草稿')
const isDraft = computed(() => savedStatus.value === '草稿')
const versionIssue = computed(() => !version.value ? '' : !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,31}$/.test(version.value) ?
  '版本号以字母或数字开头，仅含英文、数字、点、短横线或下划线。' :
  props.versions.some(v => v.version.toLowerCase() === version.value.toLowerCase()) ? '该版本号已存在，请使用新版本号。' : '')
let request = requestId()
watch([plan, version], () => { request = requestId(); error.value = '' })
async function save() {
  if (saving.value || !version.value || !total.value || problem.value || versionIssue.value) return
  saving.value = true
  try {
    const result = await http.post(api + '/jobs/' + encodeURIComponent(props.job.jobId) + '/drafts', {
      requestId: request, version:version.value, baseRevision:props.job.baseRevision, decisions:plan.value,
    })
    show.value = false
    saved.value = result.changes
  } catch (e) {
    error.value = e.message
  } finally { saving.value = false }
}
</script>
<style scoped>
.audit { display: grid; grid-template-columns: minmax(200px,27%) minmax(0,1fr); min-height: 290px; margin-top: 10px; border: 1px solid var(--line); border-radius: 10px; overflow: hidden; font-size: 13px }
nav { padding: 8px; background: #fafafe; border-right: 1px solid var(--line); max-height: 475px; overflow: auto }
nav p { margin: 8px }
nav button { display: flex; align-items: center; justify-content: space-between; width: 100%; color: var(--text); padding: 9px; background: none; border: 1px solid transparent; border-radius: 8px; cursor: pointer; text-align: left; font: inherit; gap: 7px; overflow-wrap: anywhere }
nav button:hover { background: white }
nav button[aria-pressed=true] { background: #eee9ff; color: #6036d3; border-color: #d8caff }
.inspector { padding: 16px 18px; min-width: 0 }
.inspector select, .inspector .txt { min-width: 0; max-width: 100%; width: auto }
.inspector h3 { margin-bottom: 6px }
.compare { display: grid; grid-template-columns: 1fr 1fr; border: 1px solid var(--line); border-radius: 8px; max-height: 185px; overflow: auto }
.compare > div { padding: 9px }
.compare p { font-size: 12px; margin-bottom: 0 }
.compare > div + div { border-left: 1px solid var(--line) }
.caution summary { color: #92500d }
.caution ul { margin: 6px 0 0 18px; line-height: 1.8 }
.caution { margin: 8px 0; background: #fff9ee; color: #92500d; padding: 8px 12px; border-radius: 7px }
.actions { margin: 12px 0 }
.attr-head { margin: 15px 0 8px }
.attr-list { border: 1px solid var(--line); border-radius: 8px; max-height: 310px; overflow: auto }
.attr { display: grid; grid-template-columns: 18px 1fr minmax(85px,.65fr) 76px; gap: 8px; align-items: center; padding: 5px 10px }
.attr.heading { position: sticky; top: 0; background: #fafafe; color: var(--text-2); font-size: 12px; padding-block: 8px }
.attr .txt, .attr select { width: 100% }
.picked { background: #f7f5ff }
.conflict, .detail { padding: 0 10px 6px 36px; margin: 0; font-size: 12px }
.detail label { display: block; margin-top: 6px }
.pair { padding: 12px; margin: 8px 0; border-radius: 8px; font-weight: bold; color: var(--primary-dark); background: #f7f5ff }
.saved { margin: 12px 0 }
@media(max-width:800px) {
  .audit { display: block }
  nav { display: flex; overflow-x: auto; gap: 5px; border: none; border-bottom: 1px solid var(--line) }
  nav button { flex: none; width: auto; max-width: 200px; padding: 6px; border-color: var(--line) }
  nav p, nav small { display: none }
  .inspector { padding: 10px }
  .attr { padding: 4px; gap: 4px; grid-template-columns: 16px 1fr 78px 63px; font-size: 12px }
  .attr .txt, .attr select { padding: 3px; font-size: 12px }
}
</style>
