<template>
  <!-- 知识抽取页：抽取任务 / 候选复核 / 执行日志 三个标签页，支持结构化与非结构化抽取 -->
  <div class="page">
    <!-- 页头：标题说明、刷新按钮（loadAll）与新建抽取任务入口（openTaskModal） -->
    <div class="page-head">
      <div>
        <div class="page-title">知识抽取</div>
        <div class="page-desc">面向结构化数据与非结构化文档执行实体与关系抽取：结果先进入候选池，经人工复核通过后写入实例图谱（urn:ontology:abox:{{ tenant }}）。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
        <button class="btn btn-sm btn-primary" @click="openTaskModal()">＋ 新建抽取任务</button>
      </div>
    </div>

    <!-- 抽取 KPI 区：抽取任务数、待复核候选、候选总量、已通过入库数与通过率 -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">抽取任务</div>
        <div class="kpi-value num">{{ stats.tasks ?? '—' }}<small>个</small></div>
        <div class="kpi-foot">结构化 / 非结构化抽取</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">待复核候选</div>
        <div class="kpi-value num" style="color: #b87516">{{ stats.pending ?? '—' }}<small>条</small></div>
        <div class="kpi-foot">需人工确认后写入图谱</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">候选总量</div>
        <div class="kpi-value num">{{ stats.total ?? '—' }}<small>条</small></div>
        <div class="kpi-foot">实体与关系候选合计</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">已通过入库</div>
        <div class="kpi-value num" style="color: var(--green)">{{ stats.approved ?? '—' }}<small>条</small></div>
        <div class="kpi-foot">通过率 {{ approvalRate }}%</div>
      </div>
    </div>

    <!-- 主内容卡片：标签页切换抽取任务 / 候选复核 / 执行日志 -->
    <div class="card flush">
      <div class="tabs" style="margin: 0; padding: 0 14px">
        <div class="tab" :class="{ active: activeTab === 'tasks' }" @click="activeTab = 'tasks'">抽取任务 <span class="muted">{{ tasks.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'candidates' }" @click="activeTab = 'candidates'">候选复核 <span class="muted">{{ candidates.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'logs' }" @click="activeTab = 'logs'">执行日志 <span class="muted">{{ logs.length }}</span></div>
      </div>

      <div style="padding: 14px 16px">
        <!-- 抽取任务标签页：任务列表，支持执行抽取（runTask）、编辑、查看候选与删除 -->
        <template v-if="activeTab === 'tasks'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">结构化任务绑定数据源与源表后，真实读取数据（JDBC / TDengine REST / REST API / MinIO / 文件系统）并按字段映射生成实体候选；未绑定数据源时可使用样例数据行。非结构化任务调用 Tika 解析文档并由 LLM 抽取实体与关系（未配置 LLM Key 时返回 6xxxx 错误）。</span>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>任务名称</th>
                  <th>任务类型</th>
                  <th>数据来源</th>
                  <th>目标对象</th>
                  <th>状态</th>
                  <th>候选数</th>
                  <th>最近执行</th>
                  <th style="width: 230px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="t in tasks" :key="t.id">
                  <td class="bold" style="color: var(--text)">{{ t.name }}</td>
                  <td><span class="tag" :class="t.type?.includes('结构化') && !t.type?.includes('非') ? 'blue' : 'yellow'">{{ t.type }}</span></td>
                  <td>
                    {{ t.source || '—' }}
                    <span v-if="t.sourceTable" class="muted fs12"> · {{ t.sourceTable }}</span>
                  </td>
                  <td>{{ t.target || '—' }}</td>
                  <td>
                    <span class="tag" :class="taskStatusClass(t.status)">
                      <i class="status-dot" :class="taskStatusDot(t.status)" style="width: 6px; height: 6px; margin-right: 4px"></i>{{ t.status }}
                    </span>
                  </td>
                  <td class="num">{{ t.records ?? 0 }}</td>
                  <td class="fs12">{{ t.lastRun || '尚未执行' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs btn-primary" :disabled="runningId === t.id" @click="runTask(t)">{{ runningId === t.id ? '执行中...' : '执行抽取' }}</button>
                      <button class="btn btn-xs" @click="openTaskModal(t)">编辑</button>
                      <button class="btn btn-xs" @click="viewTaskCandidates(t)">查看候选</button>
                      <button class="btn btn-xs btn-danger" @click="removeTask(t)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!tasks.length">
                  <td colspan="8"><div class="empty">暂无抽取任务，点击右上角「新建抽取任务」开始</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 候选复核标签页：按复核状态与任务筛选候选列表，支持通过/驳回操作 -->
        <template v-if="activeTab === 'candidates'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <label>复核状态</label>
            <select v-model="candidateStatus" style="width: 130px" @change="loadCandidates">
              <option value="all">全部</option>
              <option value="待复核">待复核</option>
              <option value="已通过">已通过</option>
              <option value="已驳回">已驳回</option>
            </select>
            <label>任务</label>
            <select v-model="candidateTaskId" style="width: 200px" @change="loadCandidates">
              <option value="">全部任务</option>
              <option v-for="t in tasks" :key="t.id" :value="String(t.id)">{{ t.name }}</option>
            </select>
            <span style="flex: 1"></span>
            <span class="chip">待复核 {{ pendingCount }}</span>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>来源任务</th>
                  <th>候选类型</th>
                  <th>候选内容</th>
                  <th>目标 / 三元组</th>
                  <th>属性 / 上下文</th>
                  <th>置信度</th>
                  <th>状态</th>
                  <th style="width: 150px">复核操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="c in candidates" :key="c.id">
                  <td class="fs12">{{ c.taskName || '—' }}</td>
                  <td>
                    <span class="tag" :class="c.type === 'relation' ? 'yellow' : 'blue'">{{ c.type === 'relation' ? '关系' : '实体' }}</span>
                  </td>
                  <td style="max-width: 200px">
                    <div class="bold" style="color: var(--text)">{{ c.name }}</div>
                    <div class="fs12 muted ellipsis" :title="c.sourceText">{{ c.sourceText || '—' }}</div>
                  </td>
                  <td style="max-width: 220px">
                    <template v-if="c.type === 'relation'">
                      <div class="fs12">{{ c.subject }} <span class="tag" style="margin: 0 3px">{{ c.predicate }}</span> {{ c.object }}</div>
                    </template>
                    <template v-else>
                      <span class="tag">{{ typeName(c.objectType) }}</span>
                      <span class="muted fs12" style="margin-left: 4px">{{ c.objectType }}</span>
                    </template>
                  </td>
                  <td style="max-width: 240px">
                    <div v-if="Object.keys(c.attributes || {}).length" class="fs12" style="line-height: 1.7">
                      <span v-for="(v, k) in c.attributes" :key="k" style="margin-right: 8px">
                        <span class="muted">{{ k }}:</span> {{ v }}
                      </span>
                    </div>
                    <span v-else class="muted">—</span>
                  </td>
                  <td style="width: 90px">
                    <div class="fs12 bold" :style="{ color: confidenceColor(c.confidence) }">{{ Math.round((c.confidence || 0) * 100) }}%</div>
                    <div class="bar-wrap mt8" style="height: 5px"><i :style="{ width: Math.round((c.confidence || 0) * 100) + '%' }"></i></div>
                  </td>
                  <td>
                    <span class="tag" :class="c.status === '待复核' ? 'yellow' : c.status === '已通过' ? 'green' : 'red'">{{ c.status }}</span>
                  </td>
                  <td>
                    <div v-if="c.status === '待复核'" class="actions">
                      <button class="btn btn-xs btn-primary" :disabled="busy" @click="review(c, 'approve')">通过</button>
                      <button class="btn btn-xs btn-danger" :disabled="busy" @click="review(c, 'reject')">驳回</button>
                    </div>
                    <span v-else class="muted fs12">{{ c.createdAt || '' }}</span>
                  </td>
                </tr>
                <tr v-if="!candidates.length">
                  <td colspan="8"><div class="empty">暂无抽取候选</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 执行日志标签页：按任务筛选抽取执行事件日志 -->
        <template v-if="activeTab === 'logs'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <label>任务</label>
            <select v-model="logTaskId" style="width: 220px" @change="loadLogs">
              <option value="">全部任务</option>
              <option v-for="t in tasks" :key="t.id" :value="String(t.id)">{{ t.name }}</option>
            </select>
            <span style="flex: 1"></span>
            <button class="btn btn-sm" @click="loadLogs">刷新日志</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>时间</th>
                  <th>任务</th>
                  <th>事件</th>
                  <th>说明</th>
                  <th>记录数</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="l in logs" :key="l.id">
                  <td class="fs12 mono">{{ l.createdAt }}</td>
                  <td>{{ l.taskName || '—' }}</td>
                  <td><span class="tag" :class="l.event?.includes('失败') ? 'red' : l.event?.includes('完成') ? 'green' : 'blue'">{{ l.event }}</span></td>
                  <td style="max-width: 520px">{{ l.message }}</td>
                  <td class="num">{{ l.records ?? 0 }}</td>
                </tr>
                <tr v-if="!logs.length">
                  <td colspan="5"><div class="empty">暂无执行日志</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </div>
    </div>

    <!-- 抽取任务弹窗：按任务类型（结构化/非结构化）动态展示配置项，提交调用 submitTask -->
    <Modal v-model="taskModal" :title="taskForm.id ? '编辑抽取任务' : '新建抽取任务'" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>任务名称 *</label>
          <input v-model="taskForm.name" class="txt" placeholder="如 设备台账字段抽取" />
        </div>
        <div class="field">
          <label>任务类型</label>
          <select v-model="taskForm.type">
            <option value="结构化">结构化</option>
            <option value="非结构化">非结构化</option>
          </select>
        </div>
        <div class="field">
          <label>{{ taskForm.type === '结构化' ? '数据来源说明' : '数据来源' }}</label>
          <input v-model="taskForm.source" class="txt" placeholder="如 资产台账表 / 运维规程.pdf" />
        </div>
        <div class="field">
          <label>目标对象（多个用逗号分隔）</label>
          <input v-model="taskForm.target" class="txt" placeholder="如 Device,Site" list="target-object-options" />
          <datalist id="target-object-options">
            <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}</option>
          </datalist>
        </div>
        <template v-if="taskForm.type === '结构化'">
          <div class="field">
            <label>绑定数据源（真实抽取）</label>
            <select v-model.number="taskForm.sourceId" @change="onExtSourceChange">
              <option :value="0">不绑定（使用样例数据行）</option>
              <option v-for="d in datasources" :key="d.id" :value="d.id">{{ d.name }}（{{ d.type }}）</option>
            </select>
          </div>
          <div class="field">
            <label>源表 / 主题 / 文件</label>
            <input v-model="taskForm.sourceTable" class="txt mono" list="ext-table-options" placeholder="如 energy_device；MinIO 填 bucket/object" />
            <datalist id="ext-table-options">
              <option v-for="t in sourceTables" :key="t" :value="t" />
            </datalist>
          </div>
          <div class="field">
            <label>字段映射（可选）</label>
            <select v-model.number="taskForm.mappingId">
              <option :value="0">不使用映射（同名字段写入）</option>
              <option v-for="m in availableMappings" :key="m.id" :value="m.id">{{ m.name }}（{{ m.target }}）</option>
            </select>
          </div>
          <div class="field">
            <label>最大读取行数</label>
            <input v-model.number="taskForm.limit" type="number" min="1" max="2000" class="txt" />
          </div>
          <div class="field full">
            <label>样例数据行（JSON 数组，可选；仅未绑定数据源时作为兜底，两者都为空将无法执行）</label>
            <textarea v-model="taskForm.sampleRowsText" class="txt mono" rows="4" placeholder='[{"code":"PV-EXT-01","name":"抽取光伏设备","energyType":"光伏","capacityKw":"80"}]'></textarea>
          </div>
        </template>
        <template v-else>
          <div class="field full">
            <label>待抽取文本（留空则需在配置中绑定 MinIO 文件，此处用于演示）</label>
            <textarea
              v-model="taskForm.sampleText"
              class="txt"
              rows="5"
              placeholder="例如：2026年6月，华东一号能源站完成储能设备巡检，储能变流器 PCS-01 运行正常，额定功率 500 kW。"
            ></textarea>
          </div>
          <div class="field full">
            <label>抽取指令（可选）</label>
            <input v-model="taskForm.instruction" class="txt" placeholder="如：抽取设备名称、设备类型与关键参数" />
          </div>
        </template>
      </div>
      <template #footer>
        <button class="btn" @click="taskModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitTask">{{ busy ? '保存中...' : '保存任务' }}</button>
      </template>
    </Modal>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'

/** 当前租户标识（用于页面说明中的图谱命名空间展示，默认 default） */
const tenant = localStorage.getItem('ontology_tenant') || 'default'
/** 页面数据加载中标记 */
const loading = ref(false)
/** 弹窗表单提交/复核操作进行中标记 */
const busy = ref(false)
/** 正在执行抽取的任务 ID（禁用对应按钮并显示执行中文案） */
const runningId = ref<number | null>(null)
/** 当前激活标签页：tasks（抽取任务）/ candidates（候选复核）/ logs（执行日志） */
const openCandidates = useRoute().query.tab === 'candidates'
const activeTab = ref(openCandidates ? 'candidates' : 'tasks')

/** 抽取任务列表（GET /api/extract/tasks） */
const tasks = ref<any[]>([])
/** 抽取候选列表（GET /api/extract/candidates） */
const candidates = ref<any[]>([])
/** 执行日志列表（GET /api/extract/logs） */
const logs = ref<any[]>([])
/** 本体对象类型列表（GET /api/ontology/objects） */
const objects = ref<any[]>([])
/** 数据源列表（GET /api/datasource/datasources） */
const datasources = ref<any[]>([])
/** 字段映射列表（GET /api/datasource/mappings） */
const mappings = ref<any[]>([])
/** 当前绑定数据源可用的表 / 主题 / 文件清单 */
const sourceTables = ref<string[]>([])
/** 抽取统计（GET /api/extract/stats 返回：tasks、pending、total、approved） */
const stats = ref<any>({})

/** 候选复核状态筛选：all / 待复核 / 已通过 / 已驳回 */
const candidateStatus = ref(openCandidates ? '待复核' : 'all')
/** 候选列表按任务筛选（字符串形式的任务 ID，空=全部） */
const candidateTaskId = ref('')
/** 执行日志按任务筛选（字符串形式的任务 ID，空=全部） */
const logTaskId = ref('')

/** 候选通过率（百分比取整）：approved / total，无候选时为 0 */
const approvalRate = computed(() => {
  const total = Number(stats.value.total || 0)
  const approved = Number(stats.value.approved || 0)
  if (!total) return 0
  return Math.round((approved / total) * 100)
})

/** 当前候选列表中状态为「待复核」的数量 */
const pendingCount = computed(() => candidates.value.filter((c) => c.status === '待复核').length)

/**
 * 将本体对象编码转换为中文名称。
 * @param code 对象类型编码
 */
function typeName(code: string) {
  const o = objects.value.find((x) => x.code === code)
  return o ? o.cn : code || '—'
}

/** 任务状态映射为标签样式类名：待复核黄、运行中蓝、失败红、已完成绿、其他灰 */
function taskStatusClass(s: string) {
  if (s === '待复核') return 'yellow'
  if (s === '运行中') return 'blue'
  if (s === '失败') return 'red'
  if (s === '已完成') return 'green'
  return 'gray'
}
/** 任务状态映射为状态点样式类名：待复核 warn、运行中 blue、失败 danger、其他无 */
function taskStatusDot(s: string) {
  if (s === '待复核') return 'warn'
  if (s === '运行中') return 'blue'
  if (s === '失败') return 'danger'
  return ''
}

/** 根据置信度（0~1）返回颜色：≥85% 绿，≥70% 黄，其余红 */
function confidenceColor(v: number) {
  const p = Math.round((v || 0) * 100)
  if (p >= 85) return 'var(--green)'
  if (p >= 70) return 'var(--yellow)'
  return 'var(--red)'
}

/**
 * 加载抽取任务列表（GET /api/extract/tasks）。
 */
async function loadTasks() {
  tasks.value = (await http.get('/api/extract/tasks')) || []
}

/**
 * 加载抽取候选列表（GET /api/extract/candidates）。
 * 按当前筛选条件携带 taskId 与 status 参数（均为可选）。
 */
async function loadCandidates() {
  const params: any = {}
  if (candidateTaskId.value) params.taskId = candidateTaskId.value
  if (candidateStatus.value && candidateStatus.value !== 'all') params.status = candidateStatus.value
  candidates.value = (await http.get('/api/extract/candidates', params)) || []
}

/**
 * 加载抽取执行日志（GET /api/extract/logs）。
 * 按当前筛选条件携带 taskId 参数（可选）。
 */
async function loadLogs() {
  const params: any = {}
  if (logTaskId.value) params.taskId = logTaskId.value
  logs.value = (await http.get('/api/extract/logs', params)) || []
}

/**
 * 加载抽取统计指标（GET /api/extract/stats）。
 */
async function loadStats() {
  stats.value = (await http.get('/api/extract/stats')) || {}
}

/**
 * 加载抽取页全部数据。
 * 并发执行任务、候选、日志、统计加载，并额外请求本体对象、数据源与字段映射供弹窗下拉使用；
 * 使用 Promise.allSettled 容错，任一失败提示「部分抽取数据加载失败」。
 */
async function loadAll() {
  loading.value = true
  try {
    const res = await Promise.allSettled([
      loadTasks(),
      loadCandidates(),
      loadLogs(),
      loadStats(),
      http.get('/api/ontology/objects'),
      (JSON.parse(localStorage.getItem('ontology_user') || '{}')?.roleCode === 'readonly' ? Promise.resolve([]) : http.get('/api/datasource/datasources')),
      (JSON.parse(localStorage.getItem('ontology_user') || '{}')?.roleCode === 'readonly' ? Promise.resolve([]) : http.get('/api/datasource/mappings')),
    ])
    if (res[4].status === 'fulfilled') objects.value = (res[4].value as any) || []
    if (res[5].status === 'fulfilled') datasources.value = (res[5].value as any) || []
    if (res[6].status === 'fulfilled') mappings.value = (res[6].value as any) || []
    if (res.some((r) => r.status === 'rejected')) ElMessage.error('部分抽取数据加载失败')
  } finally {
    loading.value = false
  }
}

/** 抽取任务弹窗显隐状态 */
const taskModal = ref(false)
/** 抽取任务表单：结构化任务使用 sourceId/sourceTable/mappingId/limit/sampleRowsText，非结构化任务使用 sampleText/instruction；config 保存原始配置用于合并更新 */
const taskForm = reactive<any>({
  id: 0,
  name: '',
  type: '结构化',
  sourceId: 0,
  sourceTable: '',
  mappingId: 0,
  limit: 200,
  source: '',
  target: 'Device',
  sampleRowsText: '',
  sampleText: '',
  instruction: '',
  config: {},
})

/** 可选字段映射：未绑定数据源时返回全部映射，否则仅返回属于该数据源的映射 */
const availableMappings = computed(() => {
  const dsId = Number(taskForm.sourceId) || 0
  if (!dsId) return mappings.value
  return mappings.value.filter((m) => Number(m.dsId) === dsId)
})

/**
 * 加载指定数据源的表 / 主题 / 文件清单（GET /api/datasource/datasources/:id/tables）。
 * 无 dsId 或失败时置为空数组。
 * @param dsId 数据源 ID
 */
async function loadExtTables(dsId: number) {
  sourceTables.value = []
  if (!dsId) return
  try {
    sourceTables.value = (await http.get(`/api/datasource/datasources/${dsId}/tables`)) || []
  } catch {
    sourceTables.value = []
  }
}

/**
 * 任务弹窗中数据源变更处理：
 * - 若数据来源描述为空，自动填入数据源名称；
 * - 若已选字段映射不属于新数据源，则重置映射选择；
 * - 重新加载新数据源的表清单。
 */
function onExtSourceChange() {
  const dsId = Number(taskForm.sourceId) || 0
  const ds = datasources.value.find((d) => Number(d.id) === dsId)
  if (ds && !taskForm.source) taskForm.source = ds.name
  if (taskForm.mappingId) {
    const m = mappings.value.find((x) => Number(x.id) === Number(taskForm.mappingId))
    if (m && Number(m.dsId) !== dsId) taskForm.mappingId = 0
  }
  loadExtTables(dsId)
}

/**
 * 打开抽取任务弹窗。
 * 传入任务对象为编辑态，从 task.config 中还原数据源绑定、源表、映射、行数上限、样例数据与文本；
 * 否则为新建态使用表单默认值。打开后加载绑定数据源的表清单。
 * @param t 可选，待编辑的抽取任务
 */
function openTaskModal(t?: any) {
  const cfg = t?.config || {}
  Object.assign(taskForm, {
    id: t?.id || 0,
    name: t?.name || '',
    type: t?.type || '结构化',
    sourceId: Number(t?.sourceId || cfg.datasourceId || 0),
    sourceTable: cfg.sourceTable || cfg.table || '',
    mappingId: Number(cfg.mappingId || 0),
    limit: Number(cfg.limit || 200),
    source: t?.source || '',
    target: t?.target || 'Device',
    sampleRowsText: cfg.sampleRows ? JSON.stringify(cfg.sampleRows, null, 2) : '',
    sampleText: cfg.sampleText || '',
    instruction: cfg.instruction || '',
    config: cfg,
  })
  taskModal.value = true
  loadExtTables(Number(taskForm.sourceId) || 0)
}

/**
 * 提交抽取任务表单（核心保存逻辑）。
 *
 * 校验：任务名称必填。
 * 按任务类型组装 config：
 * - 结构化：仅当同时绑定数据源与源表时写入 datasourceId / sourceTable，否则删除；
 *   写入 mappingId（可选）与 limit（限制在 1~2000）；
 *   解析样例数据行 JSON（必须为数组，非法时提示并中止）；既无真实数据源又无样例数据时提示中止；
 *   清理非结构化字段 sampleText / instruction；
 * - 非结构化：写入 sampleText 与 instruction，清理结构化字段 sampleRows / datasourceId / sourceTable / mappingId。
 * 最终按 id 新增（POST /api/extract/tasks）或更新（PUT /api/extract/tasks/:id），
 * 成功后提示并关闭弹窗，loadAll 刷新数据。
 */
async function submitTask() {
  if (!taskForm.name.trim()) {
    ElMessage.warning('请填写任务名称')
    return
  }
  const config: any = { ...(taskForm.config || {}) }
  const sourceId = Number(taskForm.sourceId) || 0
  if (taskForm.type === '结构化') {
    const hasRealSource = sourceId > 0 && String(taskForm.sourceTable || '').trim() !== ''
    if (hasRealSource) {
      config.datasourceId = sourceId
      config.sourceTable = String(taskForm.sourceTable || '').trim()
    } else {
      delete config.datasourceId
      delete config.sourceTable
    }
    if (Number(taskForm.mappingId) > 0) config.mappingId = Number(taskForm.mappingId)
    else delete config.mappingId
    config.limit = Math.min(Math.max(Number(taskForm.limit) || 200, 1), 2000)
    if (taskForm.sampleRowsText.trim()) {
      try {
        const parsed = JSON.parse(taskForm.sampleRowsText)
        if (!Array.isArray(parsed)) throw new Error('not array')
        config.sampleRows = parsed
      } catch {
        ElMessage.error('样例数据行必须是合法的 JSON 数组')
        return
      }
    } else {
      delete config.sampleRows
    }
    if (!hasRealSource && !config.sampleRows) {
      ElMessage.warning('请绑定数据源与源表，或填写样例数据行')
      return
    }
    delete config.sampleText
    delete config.instruction
  } else {
    config.sampleText = taskForm.sampleText
    config.instruction = taskForm.instruction
    delete config.sampleRows
    delete config.datasourceId
    delete config.sourceTable
    delete config.mappingId
  }
  busy.value = true
  try {
    const payload = {
      name: taskForm.name.trim(),
      type: taskForm.type,
      sourceId: taskForm.type === '结构化' ? sourceId : 0,
      source: taskForm.source,
      target: taskForm.target,
      config,
    }
    if (taskForm.id) await http.put(`/api/extract/tasks/${taskForm.id}`, payload)
    else await http.post('/api/extract/tasks', payload)
    ElMessage.success('抽取任务已保存')
    taskModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 执行抽取任务。
 * 调用 POST /api/extract/tasks/:id/run，由后端执行实体/关系抽取并生成候选记录：
 * - 成功后提示生成候选数量，刷新全部数据并自动切换到「候选复核」标签页；
 * - 失败时提示错误并仍刷新数据；finally 清除 runningId。
 * @param t 目标抽取任务
 */
async function runTask(t: any) {
  runningId.value = t.id
  try {
    const res = await http.post(`/api/extract/tasks/${t.id}/run`, {})
    ElMessage.success(`任务「${t.name}」执行完成，生成候选 ${res?.records ?? 0} 条`)
    await loadAll()
    activeTab.value = 'candidates'
  } catch (e: any) {
    ElMessage.error(e?.message || '任务执行失败')
    await loadAll()
  } finally {
    runningId.value = null
  }
}

/**
 * 删除抽取任务：二次确认后调用 DELETE /api/extract/tasks/:id（候选记录与日志一并删除），
 * 成功后 loadAll 刷新。
 * @param t 目标抽取任务
 */
async function removeTask(t: any) {
  try {
    await ElMessageBox.confirm(`确认删除任务「${t.name}」？其候选记录与日志将一并删除。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/extract/tasks/${t.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

/**
 * 查看指定任务的候选记录：按该任务 ID 过滤、重置状态筛选，并切换到「候选复核」标签页加载候选。
 * @param t 抽取任务
 */
function viewTaskCandidates(t: any) {
  candidateTaskId.value = String(t.id)
  candidateStatus.value = 'all'
  activeTab.value = 'candidates'
  loadCandidates()
}

/**
 * 复核抽取候选（通过 / 驳回）。
 * 先二次确认 → 调用 POST /api/extract/candidates/:id/review 提交 { action }：
 * - 驳回：提示已驳回；
 * - 通过但后端返回 warning（如关系端点缺失未写入图谱）：警告提示；
 * - 通过并成功写入实例图谱：成功提示；
 * 完成后并发刷新候选列表、统计与日志；finally 复位 busy。
 * @param c      候选记录
 * @param action 'approve' 通过 | 'reject' 驳回
 */
async function review(c: any, action: 'approve' | 'reject') {
  const label = action === 'approve' ? '通过' : '驳回'
  try {
    await ElMessageBox.confirm(
      action === 'approve'
        ? `确认通过候选「${c.name}」？实体将写入实例图谱，关系需主体与客体节点均已存在。`
        : `确认驳回候选「${c.name}」？`,
      '复核确认',
      { type: 'warning' },
    )
  } catch {
    return
  }
  busy.value = true
  try {
    const res = await http.post(`/api/extract/candidates/${c.id}/review`, { action })
    if (action === 'reject') {
      ElMessage.success('已驳回')
    } else if (res?.warning) {
      ElMessage.warning(`已通过但未写入图谱：${res.warning}`)
    } else {
      ElMessage.success('已通过并写入实例图谱')
    }
    await Promise.all([loadCandidates(), loadStats(), loadLogs()])
  } catch (e: any) {
    ElMessage.error(e?.message || '复核失败')
  } finally {
    busy.value = false
  }
}

// 页面挂载后加载抽取任务、候选、日志、统计与基础下拉数据
onMounted(loadAll)
</script>
