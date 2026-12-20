<template>
  <div class="page">
    <!-- 页面头部：标题说明 + 视图切换（概念图谱/实例图谱）+ 重新布局 / SPARQL 查询 / 新增节点 / 新增关系 -->
    <div class="page-head">
      <div>
        <div class="page-title">知识图谱</div>
        <div class="page-desc">本体 Schema 约束下的概念图谱与实例图谱探索：支持类型过滤、邻居展开、路径查询、节点与关系写入（写入前自动校验定义域与值域）。</div>
      </div>
      <div class="page-actions">
        <div class="pill-tabs">
          <div class="pill-tab" :class="{ active: mode === 'concept' }" @click="switchMode('concept')">概念图谱</div>
          <div class="pill-tab" :class="{ active: mode === 'instance' }" @click="switchMode('instance')">实例图谱</div>
        </div>
        <button class="btn btn-sm" @click="relayout">重新布局</button>
        <button class="btn btn-sm" @click="openSparql">SPARQL 查询</button>
        <button class="btn btn-sm btn-ghost" @click="openNodeModal">＋ 新增节点</button>
        <button class="btn btn-sm btn-primary" @click="openEdgeModal">＋ 新增关系</button>
      </div>
    </div>

    <!-- 过滤栏：实例模式按对象类型过滤并展示租户；概念模式展示 Schema 命名图信息；右侧展示节点/关系/三元组统计与刷新 -->
    <div class="filter-bar">
      <template v-if="mode === 'instance'">
        <label>对象类型</label>
        <select v-model="typeFilter" style="width: 170px" @change="loadGraph">
          <option value="">全部类型</option>
          <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
        </select>
        <span class="muted fs12">租户：{{ tenantLabel }}</span>
      </template>
      <template v-else>
        <span class="chip"><i class="dot"></i>Schema 命名图：urn:ontology:schema</span>
        <span class="muted fs12">概念图谱只读展示已同步到 Fuseki 的本体定义</span>
      </template>
      <span style="flex: 1"></span>
      <span class="chip">节点 {{ currentNodes.length }}</span>
      <span class="chip">关系 {{ currentEdges.length }}</span>
      <span class="chip">图谱三元组 {{ formatNum(stats.triples) }}</span>
      <button class="btn btn-sm" :disabled="loading" @click="loadGraph">{{ loading ? '加载中...' : '刷新' }}</button>
    </div>

    <!-- 图谱主体：左侧为 G6 画布容器，右侧为详情/路径查询/快捷入口面板 -->
    <div class="graph-wrap">
      <div class="graph-canvas">
        <!-- G6 图渲染容器：由 ensureGraph / renderGraph 初始化与绘制 -->
        <div ref="container" class="g6-container"></div>
        <div class="graph-tip">
          {{ mode === 'concept' ? '滚轮缩放 · 拖拽画布 · 点击节点/关系查看定义' : '点击节点查看属性 · 右侧可展开邻居与路径查询 · 支持拖拽节点' }}
        </div>
        <div v-if="!currentNodes.length && !loading" class="empty" style="position: absolute; inset: 0; display: flex; align-items: center; justify-content: center; flex-direction: column">
          暂无图谱数据
          <button class="btn btn-sm btn-ghost mt8" @click="loadGraph">重新加载</button>
        </div>
      </div>

      <!-- 右侧详情面板：选中节点/关系的属性与本体定义 -->
      <div class="detail-panel">
        <div class="card">
          <div class="card-title">
            <span>{{ selected ? (selected.kind === 'node' ? '节点详情' : '关系详情') : '选中对象' }}</span>
            <span v-if="selected" class="tag" :class="selected.kind === 'node' ? 'blue' : 'yellow'">{{ selected.kind === 'node' ? '节点' : '关系' }}</span>
          </div>

          <!-- 节点详情：名称/类型/标识/URI/属性；实例模式下可展开邻居或设为路径起点/终点 -->
          <template v-if="selected && selected.kind === 'node'">
            <div class="kv-grid">
              <div class="k">名称</div>
              <div class="v bold">{{ selected.data.label }}</div>
              <div class="k">类型</div>
              <div class="v">{{ selected.data.typeName || selected.data.type }}<span class="muted">（{{ selected.data.type }}）</span></div>
              <div class="k">标识</div>
              <div class="v mono fs12">{{ selected.data.localId }}</div>
              <div class="k">URI</div>
              <div class="v mono fs12" style="word-break: break-all">{{ selected.data.id }}</div>
            </div>
            <template v-if="propEntries.length">
              <div class="divider"></div>
              <div class="mini-title">属性</div>
              <div class="kv-grid">
                <template v-for="kv in propEntries" :key="kv[0]">
                  <div class="k">{{ kv[0] }}</div>
                  <div class="v">{{ kv[1] }}</div>
                </template>
              </div>
            </template>
            <div class="divider"></div>
            <div v-if="mode === 'instance'" class="row wrap">
              <button class="btn btn-sm btn-ghost" :disabled="busy" @click="expandSelected">展开邻居</button>
              <button class="btn btn-sm" @click="setEndpoint('from', selected.data.id)">设为路径起点</button>
              <button class="btn btn-sm" @click="setEndpoint('to', selected.data.id)">设为路径终点</button>
            </div>
            <div v-else class="note">概念节点来源于本体对象类型，可在「本体模型构建」中维护属性与关系后发布。</div>
          </template>

          <!-- 关系详情：关系名称/标识与本体关系定义（定义域、值域、基数、可逆、建模目标、说明） -->
          <template v-else-if="selected && selected.kind === 'edge'">
            <div class="kv-grid">
              <div class="k">关系名称</div>
              <div class="v bold">{{ edgeDef?.name || selected.data.label }}</div>
              <div class="k">关系标识</div>
              <div class="v mono fs12">{{ selected.data.relationKey }}</div>
              <template v-if="edgeDef">
                <div class="k">定义域</div>
                <div class="v">{{ typeName(edgeDef.subject) }} <span class="muted">（{{ edgeDef.subject }}）</span></div>
                <div class="k">值域</div>
                <div class="v">{{ typeName(edgeDef.object) }} <span class="muted">（{{ edgeDef.object }}）</span></div>
                <div class="k">基数</div>
                <div class="v">{{ edgeDef.card }}</div>
                <div class="k">可逆</div>
                <div class="v">{{ edgeDef.reversible ? '是' : '否' }}<span v-if="edgeDef.reversible" class="muted"> · 反向：{{ edgeDef.rev }}</span></div>
                <div class="k">建模目标</div>
                <div class="v">{{ edgeDef.target || '—' }}</div>
                <div class="k">说明</div>
                <div class="v">{{ edgeDef.desc || '—' }}</div>
              </template>
              <template v-if="mode === 'instance'">
                <div class="k">起点</div>
                <div class="v mono fs12">{{ nodeLabel(selected.data.source) }}</div>
                <div class="k">终点</div>
                <div class="v mono fs12">{{ nodeLabel(selected.data.target) }}</div>
              </template>
            </div>
          </template>

          <div v-else class="empty" style="padding: 24px 8px">
            点击画布中的节点或关系<br />查看其属性与本体定义
          </div>
        </div>

        <!-- 路径查询面板（仅实例模式）：展示起点/终点、查询结果与路径节点链 -->
        <div v-if="mode === 'instance'" class="card">
          <div class="card-title">路径查询<span class="sub">无权 BFS 最短路径</span></div>
          <div class="field mb12">
            <label>起点节点</label>
            <input v-model="pathFrom" class="txt mono" placeholder="点击节点后设为起点" readonly />
          </div>
          <div class="field mb12">
            <label>终点节点</label>
            <input v-model="pathTo" class="txt mono" placeholder="点击节点后设为终点" readonly />
          </div>
          <div class="row">
            <button class="btn btn-sm btn-primary" :disabled="!pathFrom || !pathTo || busy" @click="queryPath">查询最短路径</button>
            <button class="btn btn-sm" @click="clearPath">清除</button>
          </div>
          <div v-if="pathResult" class="mt12">
            <div class="tag" :class="pathResult.found ? 'green' : 'red'">{{ pathResult.message }}</div>
            <div v-if="pathResult.found" class="mt8 fs12 text-2" style="line-height: 1.9">
              <template v-for="(n, idx) in pathResult.nodes" :key="n.id">
                <span class="bold">{{ n.label }}</span>
                <span v-if="idx < pathResult.edges.length" class="muted"> — {{ pathResult.edges[idx]?.label || pathResult.edges[idx]?.relationKey }} → </span>
              </template>
            </div>
          </div>
        </div>

        <!-- 快捷入口说明（仅实例模式）：说明新增节点/关系写入的 ABox 命名图与后端校验规则 -->
        <div v-if="mode === 'instance'" class="card">
          <div class="card-title">快捷入口</div>
          <div class="note" style="margin-top: 0">
            新增节点与关系会实时写入租户 ABox 命名图（urn:ontology:abox:{{ tenant }}），关系写入前由后端依据 ont_relation 的定义域/值域与对象继承链进行校验，不合法时返回 41002 错误。
          </div>
        </div>
      </div>
    </div>

    <!-- 新增节点弹窗：选择对象类型、填写节点标识/名称/状态与扩展属性 JSON -->
    <Modal v-model="nodeModal" title="新增实例节点" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>对象类型 *</label>
          <select v-model="nodeForm.type">
            <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
          </select>
        </div>
        <div class="field">
          <label>节点标识（唯一）*</label>
          <input v-model="nodeForm.id" class="txt" placeholder="如 PV-DEMO-01" />
        </div>
        <div class="field">
          <label>节点名称 / 标签 *</label>
          <input v-model="nodeForm.label" class="txt" placeholder="如 演示光伏站点" />
        </div>
        <div class="field">
          <label>状态</label>
          <input v-model="nodeForm.status" class="txt" placeholder="运行 / 在线 / 告警" />
        </div>
        <div class="field full">
          <label>扩展属性（JSON 对象，可选）</label>
          <textarea v-model="nodeForm.propsText" class="txt mono" rows="4" placeholder='{"code":"PV-DEMO-01","energyType":"光伏","capacityKw":"120"}'></textarea>
          <span class="hint">属性将写入 urn:ontology:attr:{key} 谓词；与上方字段合并，name 取节点名称。</span>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="nodeModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitNode">{{ busy ? '写入中...' : '确认写入' }}</button>
      </template>
    </Modal>

    <!-- 新增关系弹窗：选择起点/终点节点与关系定义，展示所选关系的定义域/值域约束提示 -->
    <Modal v-model="edgeModal" title="新增实例关系" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>起点节点 *</label>
          <select v-model="edgeForm.source">
            <option value="">请选择</option>
            <option v-for="n in currentNodes" :key="n.id" :value="n.id">{{ n.label }}（{{ n.typeName || n.type }}）</option>
          </select>
        </div>
        <div class="field">
          <label>终点节点 *</label>
          <select v-model="edgeForm.target">
            <option value="">请选择</option>
            <option v-for="n in currentNodes" :key="n.id" :value="n.id">{{ n.label }}（{{ n.typeName || n.type }}）</option>
          </select>
        </div>
        <div class="field full">
          <label>关系定义 *</label>
          <select v-model="edgeForm.relationKey">
            <option value="">请选择关系</option>
            <option v-for="r in relations" :key="r.relationKey" :value="r.relationKey">
              {{ r.name }}（{{ r.relationKey }}）：{{ typeName(r.subject) }} → {{ typeName(r.object) }}
            </option>
          </select>
          <span v-if="selectedRelation" class="hint">
            约束：起点须为「{{ typeName(selectedRelation.subject) }}」或其子类型，终点须为「{{ typeName(selectedRelation.object) }}」或其子类型；基数 {{ selectedRelation.card }}。
          </span>
        </div>
      </div>
      <div class="note">同一主语同一关系谓词重复写入时，后端会先删除旧三元组再插入，保证关系写入幂等。</div>
      <template #footer>
        <button class="btn" @click="edgeModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitEdge">{{ busy ? '写入中...' : '确认写入' }}</button>
      </template>
    </Modal>

    <!-- SPARQL 只读查询弹窗：输入查询语句、恢复示例、执行查询并展示结果表格 -->
    <Modal v-model="sparqlModal" title="SPARQL 只读查询" width="xwide">
      <textarea v-model="sparqlText" class="txt mono" rows="7" spellcheck="false"></textarea>
      <div class="row mt8">
        <button class="btn btn-sm btn-primary" :disabled="busy" @click="runSparql">{{ busy ? '查询中...' : '执行查询' }}</button>
        <button class="btn btn-sm" @click="resetSparql">恢复示例</button>
        <span class="muted fs12">仅允许 SELECT / ASK / CONSTRUCT / DESCRIBE，写操作会被后端 41004 拒绝</span>
      </div>
      <div v-if="sparqlResult" class="mt12">
        <div class="mini-title">结果 {{ sparqlResult.count }} 行</div>
        <div v-if="sparqlRows.length" class="table-wrap" style="max-height: 320px; overflow: auto; border: 1px solid var(--line); border-radius: 8px">
          <table>
            <thead>
              <tr>
                <th v-for="col in sparqlCols" :key="col">{{ col }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, i) in sparqlRows" :key="i">
                <td v-for="col in sparqlCols" :key="col" class="mono fs12" style="word-break: break-all">{{ row[col] }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="empty">查询成功，无返回行</div>
      </div>
    </Modal>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import G6 from '@antv/g6'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'

// G6 画布容器引用、G6 图实例与容器尺寸监听器
const container = ref<HTMLElement | null>(null)
let graph: any = null
let resizeObserver: ResizeObserver | null = null

// 当前视图模式：concept 概念图谱 / instance 实例图谱；加载与操作中标记
const mode = ref<'concept' | 'instance'>('concept')
const loading = ref(false)
const busy = ref(false)
// 实例图谱的对象类型过滤条件
const typeFilter = ref('')
// 当前租户标识（从 localStorage 读取）及展示文本
const tenant = ref(localStorage.getItem('ontology_tenant') || 'default')
const tenantLabel = computed(() => tenant.value)

// 本体对象类型、对象关系元数据与图谱统计（三元组数量）
const objects = ref<any[]>([])
const relations = ref<any[]>([])
const stats = ref<any>({ triples: 0 })

// 当前画布中的节点与边数据（来自 /api/graph/concept 或 /api/graph/instances 及邻居展开合并）
const currentNodes = ref<any[]>([])
const currentEdges = ref<any[]>([])

// 当前选中的节点或边（{ kind: 'node' | 'edge', data }）及选中边对应的本体关系定义
const selected = ref<any>(null)
const edgeDef = ref<any>(null)

// 路径查询的起点/终点节点 ID 与查询结果
const pathFrom = ref('')
const pathTo = ref('')
const pathResult = ref<any>(null)

// 新增节点弹窗状态与表单
const nodeModal = ref(false)
const nodeForm = reactive({ type: '', id: '', label: '', status: '运行', propsText: '' })

// 新增关系弹窗状态与表单；selectedRelation 为当前所选关系定义（用于展示约束提示）
const edgeModal = ref(false)
const edgeForm = reactive({ source: '', target: '', relationKey: '' })
const selectedRelation = computed(() => relations.value.find((r) => r.relationKey === edgeForm.relationKey))

// SPARQL 弹窗状态、查询文本、查询结果与表格行列
const sparqlModal = ref(false)
const sparqlText = ref('')
const sparqlResult = ref<any>(null)
const sparqlRows = ref<any[]>([])
const sparqlCols = ref<string[]>([])

// 节点配色盘：按节点类型哈希取色，保证同类型节点颜色一致
const palette = ['#7C5CFC', '#2E7CF6', '#22A06B', '#F2A93B', '#0EA5A5', '#E5484D', '#5B7CFA', '#B87516', '#8B5CF6', '#0F766E']

// 根据节点类型计算颜色（类型字符串哈希映射到调色盘）
function colorOf(type: string) {
  if (!type) return '#7C5CFC'
  let hash = 0
  for (let i = 0; i < type.length; i++) hash = (hash * 31 + type.charCodeAt(i)) >>> 0
  return palette[hash % palette.length]
}

// 根据对象标识解析中文名称，未找到时回退为原始标识
function typeName(code: string) {
  const found = objects.value.find((o) => o.code === code)
  return found ? found.cn : code
}

// 数字千分位格式化（中文区域），非法值回退为 0
function formatNum(v: any) {
  const n = Number(v || 0)
  return Number.isNaN(n) ? '0' : n.toLocaleString('zh-CN')
}

// 根据节点 ID 返回「标签（类型名）」文本，用于关系详情展示起止节点
function nodeLabel(id: string) {
  const n = currentNodes.value.find((x) => x.id === id)
  return n ? `${n.label}（${n.typeName || n.type}）` : id
}

// 选中节点的非空属性键值对列表（过滤 null/undefined/空串）
const propEntries = computed(() => {
  const props = selected.value?.data?.props || {}
  return Object.entries(props).filter(([, v]) => v !== null && v !== undefined && String(v) !== '')
})

// SPARQL 默认示例查询：查询 Schema 命名图中的类、标签与编码
const defaultSparql = `PREFIX owl: <http://www.w3.org/2002/07/owl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
SELECT ?cls ?label ?code WHERE {
  GRAPH <urn:ontology:schema> {
    ?cls a owl:Class .
    OPTIONAL { ?cls rdfs:label ?label }
    OPTIONAL { ?cls om:code ?code }
  }
} LIMIT 30`

// 将 SPARQL 输入框恢复为默认示例语句
function resetSparql() {
  sparqlText.value = defaultSparql
}

// 将当前节点/边数据转换为 G6 所需的数据格式：概念节点用浅底描边圆形，实例节点按类型着色，边带箭头与标签
function toG6Data() {
  const nodeIds = new Set(currentNodes.value.map((n) => n.id))
  const nodes = currentNodes.value.map((n) => {
    const color = colorOf(n.type)
    const isConcept = n.type === 'class'
    const size = isConcept ? Math.min(46, Math.max(30, 26 + (n.label || '').length * 2)) : 30
    return {
      id: n.id,
      label: n.label || n.localId || n.id,
      raw: n,
      size,
      style: {
        fill: isConcept ? '#F3F0FE' : color,
        stroke: color,
        lineWidth: isConcept ? 2 : 1.5,
        shadowColor: 'rgba(31,39,51,0.12)',
        shadowBlur: 8,
      },
      labelCfg: {
        position: 'bottom',
        offset: 6,
        style: {
          fill: '#3B4354',
          fontSize: 11,
          fontWeight: isConcept ? 600 : 400,
          background: { fill: 'rgba(255,255,255,0.82)', radius: 4, padding: [2, 4, 2, 4] } as any,
        },
      },
    }
  })
  const edges = currentEdges.value
    .filter((e) => nodeIds.has(e.source) && nodeIds.has(e.target))
    .map((e) => ({
      id: e.id,
      source: e.source,
      target: e.target,
      label: e.label || e.relationKey,
      raw: e,
      style: {
        stroke: '#B9B2D9',
        lineWidth: 1.4,
        endArrow: true,
        endArrowSize: 8,
      },
      labelCfg: {
        autoRotate: true,
        style: {
          fill: '#8A94A6',
          fontSize: 10,
          background: { fill: 'rgba(255,255,255,0.86)', radius: 4, padding: [1, 4, 1, 4] } as any,
        },
      },
    }))
  return { nodes, edges }
}

// 懒初始化 G6 图实例（仅首次创建）：配置力导向布局、拖拽/缩放交互、高亮状态样式，
// 并绑定节点点击、边点击、画布点击与布局完成自适应事件
function ensureGraph() {
  if (graph || !container.value) return
  const width = container.value.clientWidth || 820
  const height = container.value.clientHeight || 590
  graph = new G6.Graph({
    container: container.value,
    width,
    height,
    fitView: true,
    fitViewPadding: 30,
    animate: true,
    modes: { default: ['drag-canvas', 'zoom-canvas', 'drag-node'] },
    defaultNode: { type: 'circle' },
    defaultEdge: { type: 'line' },
    nodeStateStyles: {
      highlight: { lineWidth: 4, stroke: '#7C5CFC', shadowColor: 'rgba(124,92,252,0.45)', shadowBlur: 16 },
    },
    edgeStateStyles: {
      highlight: { stroke: '#7C5CFC', lineWidth: 3 },
    },
    layout: {
      type: 'force',
      preventOverlap: true,
      linkDistance: mode.value === 'concept' ? 150 : 110,
      nodeStrength: mode.value === 'concept' ? -180 : -120,
      edgeStrength: 0.5,
      collideStrength: 0.9,
      nodeSize: 36,
      alphaDecay: 0.03,
      alphaMin: 0.02,
    },
  })
  graph.on('node:click', (evt: any) => {
    const model = evt.item.getModel()
    selectNode(model)
  })
  graph.on('afterlayout', () => {
    try {
      graph.fitView(30)
    } catch {
      // ignore
    }
  })
  graph.on('edge:click', (evt: any) => {
    const model = evt.item.getModel()
    selectEdge(model)
  })
  graph.on('canvas:click', () => {
    selected.value = null
    edgeDef.value = null
  })
}

// 选中节点：记录选中状态并清空关系定义
function selectNode(model: any) {
  selected.value = { kind: 'node', data: model.raw }
  edgeDef.value = null
}

// 选中边：记录选中状态并请求 /api/graph/edge-definition 获取该关系的本体定义（定义域/值域/基数等）
async function selectEdge(model: any) {
  selected.value = { kind: 'edge', data: model.raw }
  edgeDef.value = null
  try {
    edgeDef.value = await http.get('/api/graph/edge-definition', { relationKey: model.raw.relationKey })
  } catch (e: any) {
    ElMessage.warning(e?.message || '关系定义查询失败')
  }
}

// 将当前节点/边数据渲染到 G6 画布并自适应视图
function renderGraph() {
  if (!container.value) return
  ensureGraph()
  if (!graph) return
  const data = toG6Data()
  graph.changeData(data)
  graph.fitView(30)
}

// 重新布局：清空选中与关系定义，重新设置图数据触发力导向布局
function relayout() {
  if (!graph) return
  selected.value = null
  edgeDef.value = null
  graph.changeData(toG6Data())
  graph.fitView(30)
}

// 加载图谱数据：概念模式调用 /api/graph/concept；实例模式调用 /api/graph/instances（按类型过滤、最多 300 节点），
// 加载后清空选中与路径结果并重新渲染
async function loadGraph() {
  loading.value = true
  try {
    let data: any
    if (mode.value === 'concept') {
      data = await http.get('/api/graph/concept')
    } else {
      data = await http.get('/api/graph/instances', { types: typeFilter.value || undefined, limit: 300 })
    }
    currentNodes.value = data?.nodes || []
    currentEdges.value = data?.edges || []
    selected.value = null
    edgeDef.value = null
    pathResult.value = null
    await nextTick()
    renderGraph()
  } catch (e: any) {
    ElMessage.error(e?.message || '图谱加载失败')
    currentNodes.value = []
    currentEdges.value = []
  } finally {
    loading.value = false
  }
}

// 切换概念/实例视图：清空选中与路径结果，销毁旧 G6 实例后重新加载对应图谱
function switchMode(m: 'concept' | 'instance') {
  if (mode.value === m) return
  mode.value = m
  selected.value = null
  edgeDef.value = null
  pathResult.value = null
  if (graph) {
    graph.destroy()
    graph = null
  }
  loadGraph()
}

// 并行加载图谱元数据：本体对象类型、对象关系与三元组统计，单项失败不影响其他项
async function loadMeta() {
  try {
    const [o, r, s] = await Promise.allSettled([
      http.get('/api/ontology/objects'),
      http.get('/api/ontology/relations'),
      http.get('/api/graph/stats'),
    ])
    if (o.status === 'fulfilled') objects.value = o.value || []
    if (r.status === 'fulfilled') relations.value = r.value || []
    if (s.status === 'fulfilled') stats.value = s.value || { triples: 0 }
  } catch {
    // 忽略元数据加载错误
  }
}

// 展开选中节点的邻居：POST /api/graph/expand 获取邻居节点与关系，按 ID 去重合并到当前画布后重新渲染
async function expandSelected() {
  if (!selected.value || selected.value.kind !== 'node') return
  busy.value = true
  try {
    const data = await http.post('/api/graph/expand', { nodeId: selected.value.data.id })
    const nodes = data?.nodes || []
    const edges = data?.edges || []
    // 合并到当前画布（去重）
    const nodeMap = new Map(currentNodes.value.map((n: any) => [n.id, n]))
    nodes.forEach((n: any) => nodeMap.set(n.id, n))
    const edgeMap = new Map(currentEdges.value.map((e: any) => [e.id, e]))
    edges.forEach((e: any) => edgeMap.set(e.id, e))
    currentNodes.value = Array.from(nodeMap.values())
    currentEdges.value = Array.from(edgeMap.values())
    await nextTick()
    renderGraph()
    ElMessage.success(`已展开邻居：新增/合并节点 ${nodes.length} 个、关系 ${edges.length} 条`)
  } catch (e: any) {
    ElMessage.error(e?.message || '展开失败')
  } finally {
    busy.value = false
  }
}

// 将选中节点设为路径查询起点（from）或终点（to），并清空上一次路径结果
function setEndpoint(which: 'from' | 'to', id: string) {
  if (which === 'from') pathFrom.value = id
  else pathTo.value = id
  pathResult.value = null
  ElMessage.success(which === 'from' ? '已设为路径起点' : '已设为路径终点')
}

// 查询最短路径：GET /api/graph/path 获取路径结果，并在 G6 画布上高亮路径上的节点与边
async function queryPath() {
  if (!pathFrom.value || !pathTo.value) return
  busy.value = true
  try {
    const res = await http.get('/api/graph/path', { from: pathFrom.value, to: pathTo.value })
    pathResult.value = res
    if (graph) {
      graph.getNodes().forEach((item: any) => graph.setItemState(item, 'highlight', false))
      graph.getEdges().forEach((item: any) => graph.setItemState(item, 'highlight', false))
      if (res?.found) {
        const ids = new Set((res.nodes || []).map((n: any) => n.id))
        graph.getNodes().forEach((item: any) => {
          if (ids.has(item.getModel().id)) graph.setItemState(item, 'highlight', true)
        })
        const edgeIds = new Set((res.edges || []).map((e: any) => e.id))
        graph.getEdges().forEach((item: any) => {
          if (edgeIds.has(item.getModel().id)) graph.setItemState(item, 'highlight', true)
        })
      }
    }
  } catch (e: any) {
    ElMessage.error(e?.message || '路径查询失败')
  } finally {
    busy.value = false
  }
}

// 清除路径查询：重置起终点与结果，并取消画布上所有节点/边的高亮状态
function clearPath() {
  pathFrom.value = ''
  pathTo.value = ''
  pathResult.value = null
  if (graph) {
    graph.getNodes().forEach((item: any) => graph.setItemState(item, 'highlight', false))
    graph.getEdges().forEach((item: any) => graph.setItemState(item, 'highlight', false))
  }
}

// 打开新增节点弹窗：校验已加载对象类型；概念模式下先切换到实例图谱，再预填默认类型/随机标识
function openNodeModal() {
  if (!objects.value.length) {
    ElMessage.warning('尚未加载本体对象类型')
    return
  }
  if (mode.value !== 'instance') {
    mode.value = 'instance'
    selected.value = null
    if (graph) {
      graph.destroy()
      graph = null
    }
    loadGraph()
  }
  nodeForm.type = objects.value.find((o) => o.code === 'Device')?.code || objects.value[0].code
  nodeForm.id = `node_${Date.now().toString().slice(-6)}`
  nodeForm.label = ''
  nodeForm.status = '运行'
  nodeForm.propsText = ''
  nodeModal.value = true
}

// 提交新增节点：校验必填项与扩展属性 JSON，POST /api/graph/nodes 写入租户 ABox，成功后重新加载图谱
async function submitNode() {
  if (!nodeForm.type) {
    ElMessage.warning('请选择对象类型')
    return
  }
  if (!nodeForm.id.trim() || !nodeForm.label.trim()) {
    ElMessage.warning('请填写节点标识与名称')
    return
  }
  let extra: any = {}
  if (nodeForm.propsText.trim()) {
    try {
      extra = JSON.parse(nodeForm.propsText)
      if (typeof extra !== 'object' || Array.isArray(extra)) throw new Error('not object')
    } catch {
      ElMessage.error('扩展属性必须是合法的 JSON 对象')
      return
    }
  }
  busy.value = true
  try {
    await http.post('/api/graph/nodes', {
      type: nodeForm.type,
      id: nodeForm.id.trim(),
      label: nodeForm.label.trim(),
      name: nodeForm.label.trim(),
      status: nodeForm.status.trim(),
      props: { ...extra, name: nodeForm.label.trim(), status: nodeForm.status.trim() },
    })
    ElMessage.success('节点写入成功')
    nodeModal.value = false
    await loadGraph()
  } catch (e: any) {
    ElMessage.error(e?.message || '节点写入失败')
  } finally {
    busy.value = false
  }
}

// 打开新增关系弹窗：仅实例模式且画布有节点时可用，若已选中节点则预填为起点
function openEdgeModal() {
  if (mode.value !== 'instance') {
    ElMessage.warning('请切换到实例图谱后新增关系')
    return
  }
  if (!currentNodes.value.length) {
    ElMessage.warning('当前画布暂无可选节点')
    return
  }
  edgeForm.source = selected.value?.kind === 'node' ? selected.value.data.id : ''
  edgeForm.target = ''
  edgeForm.relationKey = ''
  edgeModal.value = true
}

// 提交新增关系：校验起点/终点/关系定义，POST /api/graph/edges 写入（后端校验定义域与值域），成功后重新加载图谱
async function submitEdge() {
  if (!edgeForm.source || !edgeForm.target || !edgeForm.relationKey) {
    ElMessage.warning('请选择起点、终点与关系定义')
    return
  }
  busy.value = true
  try {
    await http.post('/api/graph/edges', {
      source: edgeForm.source,
      target: edgeForm.target,
      relationKey: edgeForm.relationKey,
    })
    ElMessage.success('关系写入成功（已通过本体定义域/值域校验）')
    edgeModal.value = false
    await loadGraph()
  } catch (e: any) {
    ElMessage.error(e?.message || '关系写入失败')
  } finally {
    busy.value = false
  }
}

// 打开 SPARQL 查询弹窗：恢复默认示例语句并清空上次查询结果
function openSparql() {
  resetSparql()
  sparqlResult.value = null
  sparqlRows.value = []
  sparqlCols.value = []
  sparqlModal.value = true
}

// 执行 SPARQL 只读查询：POST /api/graph/sparql，解析返回行并取第一行字段作为表格列头
async function runSparql() {
  if (!sparqlText.value.trim()) {
    ElMessage.warning('请输入 SPARQL 查询语句')
    return
  }
  busy.value = true
  try {
    const res = await http.post('/api/graph/sparql', { query: sparqlText.value })
    sparqlResult.value = res
    sparqlRows.value = res?.rows || []
    sparqlCols.value = sparqlRows.value.length ? Object.keys(sparqlRows.value[0]) : []
    ElMessage.success(`查询完成，返回 ${res?.count ?? 0} 行`)
  } catch (e: any) {
    ElMessage.error(e?.message || 'SPARQL 查询失败')
  } finally {
    busy.value = false
  }
}

// 页面初始化：加载元数据与图谱数据，并用 ResizeObserver 监听画布容器尺寸变化以调整 G6 画布大小
onMounted(async () => {
  await loadMeta()
  await loadGraph()
  if (container.value && typeof ResizeObserver !== 'undefined') {
    resizeObserver = new ResizeObserver(() => {
      if (graph && container.value) {
        graph.changeSize(container.value.clientWidth, container.value.clientHeight)
      }
    })
    resizeObserver.observe(container.value)
  }
})

// 组件卸载前清理：断开尺寸监听并销毁 G6 图实例，避免内存泄漏
onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  graph?.destroy()
  graph = null
})

// 打开新增关系弹窗时（实例模式下）刷新一次元数据，确保关系定义下拉为最新
watch(edgeModal, (v) => {
  if (v && mode.value === 'instance') loadMeta()
})
</script>
