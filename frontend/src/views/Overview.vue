<template>
  <div class="page dashboard">
    <div class="page-head">
      <div class="page-title">平台总览</div>
      <div class="page-actions">
        <span v-if="overviewFailed" role="alert">总览数据加载失败，请重试</span>
        <button class="btn btn-sm" :disabled="loading" @click="load">
          <Refresh class="ico" />{{ loading ? '刷新中…' : '刷新数据' }}
        </button>
      </div>
    </div>

    <div class="grid g4">
      <div v-for="m in metrics" :key="m.title" class="kpi">
        <div class="kpi-label">{{ m.title }}<component :is="m.icon" class="ico" /></div>
        <div class="kpi-value num">{{ formatNum(m.value) }}<small>{{ m.unit }}</small></div>
        <div class="kpi-foot">{{ m.detail }}</div>
      </div>
    </div>

    <div class="grid highlights mt14">
      <section class="card business">
        <div class="card-title">
          <h2>能源业务本体</h2>
          <div class="segments" role="group" aria-label="业务场景">
            <button v-for="(scene, i) in scenes" :key="scene.name" :aria-pressed="i === sceneIndex"
                    @click="sceneIndex = i">{{ scene.name }}</button>
          </div>
        </div>
        <div v-if="business" class="diagram">
          <template v-for="(code, i) in scene.nodes" :key="code">
            <router-link class="entity" :to="{ path: '/graph', query: { concept: code } }"
                         :title="'在知识图谱中查看' + entities[code].name + '定义'">
              <component :is="entities[code].icon" class="ico" />
              <span>{{ entities[code].name }}</span>
              <strong class="num">{{ formatNum(business.objects[code]) }}</strong>
            </router-link>
            <div v-if="scene.links[i]" class="edge" :class="{ reverse: scene.links[i].reverse }">
              <span>{{ scene.links[i].label }}</span>
              <i aria-hidden="true"></i>
              <span class="num">{{ formatNum(business.links[scene.links[i].key] ?? 0) }} 条</span>
            </div>
          </template>
        </div>
        <div v-else class="diagram unavailable">{{ loading ? '正在加载业务关系…' : '实例统计暂不可用' }}</div>
        <div class="caption">
          <span>当前租户的对象实例与关联条数</span>
          <router-link to="/graph?mode=instance">探索实例 <Right class="ico" /></router-link>
        </div>
        <router-link class="schema" to="/ontology" title="查看本体模型">
          <span v-for="item in schema" :key="item.label">{{ item.label }} <b class="num">{{ formatNum(item.value) }}</b></span>
          <ArrowRight class="ico" />
        </router-link>
      </section>

      <section class="card quick">
        <div class="card-title">
          <h2>快速开始</h2>
          <router-link class="text-link" to="/ontology">本体模型构建 <Right class="ico" /></router-link>
        </div>
        <div class="shortcuts">
          <router-link v-for="item in shortcuts" :key="item.path" :to="item.path" class="shortcut">
            <span class="symbol" :class="item.color"><component :is="item.icon" class="ico" /></span>
            <span><b>{{ item.title }}</b><small>{{ item.detail }}</small></span>
            <ArrowRight class="ico chevron" />
          </router-link>
        </div>
        <div class="pending">
          <router-link v-for="item in pending" :key="item.path" :to="item.path">
            {{ item.label }} <b class="num" :class="{ attention: item.count > 0 }">{{ formatNum(item.count) }}</b>
          </router-link>
        </div>
      </section>
    </div>

    <section class="card mt14 services">
      <div class="card-title">
        <h2>核心服务健康探测</h2>
        <span v-if="coreFailed" class="warn" role="alert">基础服务探测失败，请重试</span>
        <span v-else class="sub">
          <span v-if="core?.status === 'DEGRADED'" class="warn">部分基础服务异常 · </span>
          <template v-if="core">基础服务 {{ core.time?.split(' ')[1]?.slice(0, 8) }} · </template>
          <template v-if="auto?.checkedAt">Auto Ontology {{ new Date(auto.checkedAt).toLocaleTimeString('zh-CN', { hour12: false }) }} · </template>
          {{ loading ? '正在探测…' : services.filter(s => s.status === 'UP').length + ' 项正常' }}
        </span>
      </div>
      <div class="health-list">
        <div v-for="s in services" :key="s.name" class="service" :data-status="s.status">
          <div class="service-top">
            <b>{{ s.label || s.name }}</b>
            <span class="state">{{ statusNames[s.status] || '未知' }}</span>
          </div>
          <div class="service-meta">
            <span :title="s.detail" :class="{ ellipsis: s.status === 'UP' && s.name !== 'auto-ontology' }">
              {{ s.name === 'fuseki' && s.status === 'UP' ? '图谱数据集可用' : s.detail }}
            </span>
            <span v-if="s.latencyMs != null" class="num">{{ s.latencyMs }} ms</span>
          </div>
        </div>
      </div>
    </section>

    <div class="grid g2 mt14">
      <section class="card">
        <div class="card-title">
          <h2>能源形态覆盖</h2>
          <span v-if="business" class="sub">已覆盖 {{ covered }} 类 · {{ formatNum(energyTotal) }} 台设备</span>
        </div>
        <ChartBox v-if="energyTotal" :option="energyOption" height="230px" />
        <div v-else class="empty">{{ loading ? '加载中…' : business ? '暂无可分类的能源设备' : '实例统计暂不可用' }}</div>
      </section>
      <section class="card">
        <div class="card-title"><h2>智能体调用 TOP 5</h2><span class="sub">累计调用次数</span></div>
        <ChartBox v-if="overview?.topAgents?.length" :option="agentsOption" height="230px" />
        <div v-else class="empty">{{ loading ? '加载中…' : '暂无调用记录' }}</div>
      </section>
      <section class="card">
        <div class="card-title"><h2>知识资产增长趋势</h2><span class="sub">近 6 个月 · 按当前总量估算</span></div>
        <ChartBox v-if="overview?.trend" :option="growthOption" height="280px" />
        <div v-else class="empty">{{ loading ? '加载中…' : '暂无趋势数据' }}</div>
      </section>
      <section class="card">
        <div class="card-title"><h2>最新动态</h2><span class="sub">操作审计记录</span></div>
        <div v-if="overview?.feed?.length">
          <div v-for="f in overview.feed" :key="f.id" class="list-row">
            <span class="tag" :class="f.result === '成功' ? 'green' : 'red'">{{ f.result }}</span>
            <div class="grow">
              <div class="ellipsis"><b>{{ f.username }}</b> {{ f.action }} <span class="muted">{{ f.target }}</span></div>
              <div class="fs12 muted">{{ f.created_at }}</div>
            </div>
          </div>
        </div>
        <div v-else class="empty">{{ loading ? '加载中…' : '暂无动态' }}</div>
      </section>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { ArrowRight, Bell, Briefcase, ChatLineSquare, Collection, Connection, Cpu, Location,
  MagicStick, OfficeBuilding, Refresh, Right, SetUp, Share, Tickets, User } from '@element-plus/icons-vue'
import ChartBox from '../components/ChartBox.vue'
import { useAuthStore } from '../stores/auth'
import { http } from '../utils/http'

interface Service {
  name: string
  label: string
  status: string
  detail: string
  latencyMs?: number | null
  checkedAt?: string
}

const auth = useAuthStore()
const overview = ref<any>(null)
const loading = ref(false)
const overviewFailed = ref(false)
const coreFailed = ref(false)
const core = ref<{ time: string; status: string; components: Service[] }>()
const auto = ref<Service>()
const statusNames: Record<string, string> = {
  UP: '正常', DOWN: '异常', DISABLED: '未启用', UNCONFIGURED: '未配置', RESTRICTED: '待探测',
  LOADING: '探测中', UNKNOWN: '未知',
}
const services = computed<Service[]>(() => [
  ...(core.value?.components || []),
  auto.value || {
    name: 'auto-ontology', label: 'NVIDIA Auto Ontology', status: 'LOADING', detail: '正在探测服务…',
  },
])

const kpi = computed(() => overview.value?.kpi || {})
const business = computed(() => overview.value?.businessGraph)
const energy = computed<{ name: string; value: number }[]>(() => overview.value?.energyMix || [])
const covered = computed(() => energy.value.filter(d => d.value > 0).length)
const energyTotal = computed(() => energy.value.reduce((n, d) => n + d.value, 0))
const metrics = computed(() => {
  const k = kpi.value
  return [
    { title: '本体对象类型', value: k.objectTypes, unit: '类', icon: Share,
      detail: (k.currentVersion || '暂无生效版本') + ' · ' + formatNum(k.relations) + ' 条关系定义' },
    { title: '图谱三元组', value: k.triples, unit: '条', icon: Connection,
      detail: formatNum(k.instances) + ' 个实例 · ' + formatNum(k.instanceRelations) + ' 条关联' },
    { title: '知识库文档', value: k.docs, unit: '份', icon: Collection,
      detail: formatNum(k.chunks) + ' 个知识切片' },
    { title: '智能体累计调用', value: k.agentCalls, unit: '次', icon: Cpu,
      detail: formatNum(k.agents) + ' 个智能体 · 含演示基线' },
  ]
})

const entities = {
  Customer: { name: '客户', icon: OfficeBuilding }, Project: { name: '项目', icon: Briefcase },
  Site: { name: '点位', icon: Location }, Device: { name: '设备', icon: Cpu },
  Alarm: { name: '告警', icon: Bell }, WorkOrder: { name: '工单', icon: Tickets },
}
const scenes: { name: string; nodes: (keyof typeof entities)[]; links: { key: string; label: string; reverse?: boolean }[] }[] = [
  { name: '业务运营', nodes: ['Customer', 'Project', 'Site', 'Device'], links: [
    { key: 'serve', label: '服务', reverse: true }, { key: 'organize', label: '组织' }, { key: 'mount', label: '挂载' },
  ] },
  { name: '设备运维', nodes: ['Site', 'Device', 'Alarm', 'WorkOrder'], links: [
    { key: 'mount', label: '挂载' }, { key: 'generate_alarm', label: '产生' }, { key: 'drive_workorder', label: '触发' },
  ] },
]
const sceneIndex = ref(0)
const scene = computed(() => scenes[sceneIndex.value])
const schema = computed(() => [
  { label: '对象类型', value: kpi.value.objectTypes }, { label: '属性', value: kpi.value.attributes },
  { label: '对象关系', value: kpi.value.relations }, { label: '约束规则', value: kpi.value.rules },
])

const shortcuts = computed(() => {
  const k = kpi.value
  return [
    { path: '/data-modeling?tab=ai', title: 'AI 辅助建模', icon: MagicStick, color: 'purple', detail: '已配置 ' + formatNum(k.dataSources) + ' 个数据源' },
    { path: '/graph', title: '探索知识图谱', icon: Connection, color: 'blue', detail: formatNum(k.instances) + ' 个对象实例' },
    { path: '/kb', title: '知识库', icon: Collection, color: 'teal', detail: formatNum(k.docs) + ' 份文档' },
    { path: '/workbench', title: 'AI 工作台', icon: SetUp, color: 'purple', detail: formatNum(k.workflows) + ' 个工作流' },
    { path: '/agents', title: '业务智能体', icon: User, color: 'blue', detail: formatNum(k.activeAgents) + ' 个运行中' },
    { path: '/qa', title: '智能问答', icon: ChatLineSquare, color: 'teal', detail: '我的会话 ' + formatNum(k.mySessions) + ' 个' },
  ].filter(item => auth.canVisit(item.path.split('?')[0]))
})
const pending = computed(() => [
  { label: '流程待审核', count: kpi.value.pendingApprovals, path: '/workbench?tab=approvals' },
  { label: '候选待复核', count: kpi.value.pendingCandidates, path: '/extract?tab=candidates' },
  { label: '质量问题', count: kpi.value.openIssues, path: '/quality' },
])

// 独立呈现三个请求的结果，探测超时不阻塞建模与问答入口。
async function load() {
  loading.value = true
  coreFailed.value = overviewFailed.value = false
  auto.value = undefined
  await Promise.all([
    http.get('/api/overview').then(data => { overview.value = data }).catch(() => {
      overview.value = null
      overviewFailed.value = true
    }),
    http.get('/api/health').then(data => { core.value = data }).catch(() => {
      core.value = undefined
      coreFailed.value = true
    }),
    http.get('/api/overview/auto-ontology').then(data => {
      if (!data?.status) throw new Error('缺少探测结果')
      auto.value = data
    }).catch(() => {
      auto.value = { name: 'auto-ontology', label: 'NVIDIA Auto Ontology', status: 'UNKNOWN', detail: '未获取探测结果，请刷新重试' }
    }),
  ])
  loading.value = false
}
onMounted(load)

/** 图表统一配色方案 */
const colors = ['#7C5CFC', '#2E7CF6', '#22A06B', '#F2A93B', '#0EA5A5', '#E5484D']

/** 能源形态覆盖环形图配置：基于 overview.energyMix 数据生成饼图 */
const energyOption = computed(() => {
  const data = energy.value
  return {
    color: colors,
    tooltip: { trigger: 'item', formatter: '{b}: {c} 个 ({d}%)' },
    legend: { bottom: 0, icon: 'circle', itemWidth: 8, itemHeight: 8, textStyle: { fontSize: 11, color: '#5A6675' } },
    series: [
      {
        type: 'pie',
        radius: ['42%', '68%'],
        center: ['50%', '44%'],
        label: { formatter: '{b}\n{c}', fontSize: 11, color: '#5A6675', lineHeight: 16 },
        data,
      },
    ],
  }
})

/** 知识资产增长趋势折线图配置：展示近 6 个月本体对象 / 知识文档 / 三元组数量变化 */
const growthOption = computed(() => {
  const t = overview.value?.trend || { labels: [], ontology: [], docs: [], triples: [] }
  return {
    color: ['#7C5CFC', '#2E7CF6', '#22A06B'],
    tooltip: { trigger: 'axis' },
    legend: { top: 0, right: 0, icon: 'roundRect', itemWidth: 10, itemHeight: 6, textStyle: { fontSize: 11, color: '#5A6675' } },
    grid: { left: 38, right: 14, top: 34, bottom: 26 },
    xAxis: { type: 'category', data: t.labels, axisLine: { lineStyle: { color: '#E9E6F5' } }, axisLabel: { fontSize: 10.5, color: '#8A94A6' } },
    yAxis: { type: 'value', splitLine: { lineStyle: { color: '#F2F0F8' } }, axisLabel: { fontSize: 10.5, color: '#8A94A6' } },
    series: [
      { name: '本体对象', type: 'line', smooth: true, symbolSize: 5, data: t.ontology, areaStyle: { opacity: 0.08 } },
      { name: '知识文档', type: 'line', smooth: true, symbolSize: 5, data: t.docs },
      { name: '三元组', type: 'line', smooth: true, symbolSize: 5, data: t.triples },
    ],
  }
})

/** Agent 应用调用 TOP5 横向柱状图配置：取 topAgents 并反转顺序使调用量最高者显示在最上方 */
const agentsOption = computed(() => {
  const list = overview.value?.topAgents || []
  const reversed = [...list].reverse()
  return {
    color: ['#7C5CFC'],
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
    grid: { left: 100, right: 50, top: 8, bottom: 20 },
    xAxis: { type: 'value', splitLine: { lineStyle: { color: '#F2F0F8' } }, axisLabel: { fontSize: 10.5, color: '#8A94A6' } },
    yAxis: { type: 'category', data: reversed.map((a: any) => a.name), axisLine: { show: false }, axisTick: { show: false }, axisLabel: { fontSize: 11, color: '#5A6675', width: 86, overflow: 'truncate' } },
    series: [
      {
        type: 'bar',
        barWidth: 12,
        itemStyle: { borderRadius: [0, 6, 6, 0], color: '#7C5CFC' },
        label: { show: true, position: 'right', fontSize: 10.5, color: '#5A6675' },
        data: reversed.map((a: any) => a.calls),
      },
    ],
  }
})

function formatNum(v: any) {
  if (v === undefined || v === null) return '—'
  const n = Number(v)
  if (Number.isNaN(n)) return String(v)
  return n.toLocaleString('zh-CN')
}
</script>

<style scoped>
.dashboard { --muted: #687588; --accent: #6544d9; container-type: inline-size; }
.dashboard h2 { font-size: 15px; font-weight: 650; }
.dashboard a { text-decoration: none; color: inherit; }
.dashboard :is(a, button):focus-visible { outline: 2px solid var(--primary); outline-offset: 2px; }
.page-head { align-items: center; margin-bottom: 14px; }
.page-title { margin: 0; }
.ico { width: 16px; height: 16px; flex: none; }
.kpi-label { display: flex; justify-content: space-between; align-items: center; }
.kpi-label .ico { color: var(--primary); width: 18px; height: 18px; }
.kpi-foot, .card-title .sub { color: var(--muted); }
.highlights { grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr); }
.highlights .card { display: flex; flex-direction: column; padding-bottom: 0; }
.highlights .card-title { min-height: 30px; margin-bottom: 10px; }
.segments { display: flex; padding: 3px; background: #f3f2fa; border-radius: 8px; }
.segments button {
  cursor: pointer; font: inherit; font-size: 12px; font-weight: 500; line-height: 24px;
  border: none; background: none; color: var(--text-2); padding: 0 12px; border-radius: 6px;
}
.segments button[aria-pressed="true"] {
  background: #fff; color: var(--accent); font-weight: 650; box-shadow: 0 1px 4px #3124651c;
}
.diagram {
  display: flex; align-items: center; flex: 1; min-height: 146px; padding: 18px 4%;
  border-radius: 10px; border: 1px solid #e9e5fa;
  background: radial-gradient(#ddd8f6 0.75px, transparent 1px) 0 0 / 12px 12px, #f8f8ff;
}
.unavailable { justify-content: center; color: var(--muted); }
.entity {
  display: grid; justify-items: center; gap: 4px; flex: 1 0 0; padding: 11px 3px 9px;
  background: white; border: 1px solid #ded9f8; border-radius: 10px; font-size: 12.5px;
  box-shadow: 0 3px 7px #392b6a09; transition: border-color .15s, box-shadow .15s;
}
.entity .ico { width: 21px; height: 21px; color: var(--accent); }
.entity strong { font-size: 19px; line-height: 1.2; }
.entity:hover { border-color: var(--primary); box-shadow: 0 4px 10px #6143bd16; }
.edge {
  flex: .85 0 0; display: grid; gap: 6px; text-align: center; white-space: nowrap;
  color: var(--muted); font-size: 11.5px;
}
.edge i { display: block; height: 1px; background: #a998eb; position: relative; }
.edge i::after {
  content: ''; position: absolute; right: 0; top: -3px; border-left: 6px solid #9079dc;
  border-block: 3.5px solid transparent;
}
.reverse i { transform: rotate(180deg); }
.caption { display: flex; justify-content: space-between; align-items: center; color: var(--muted); font-size: 12px; margin: 10px 0 13px; }
.dashboard .text-link, .caption a {
  color: var(--accent); display: inline-flex; align-items: center; gap: 4px; font-weight: 500; font-size: 12px;
}
.dashboard .text-link:hover, .caption a:hover { text-decoration: underline; }
.schema, .pending {
  border-top: 1px solid var(--line); font-size: 12px; display: flex; justify-content: space-between;
  align-items: center; min-height: 49px; gap: 5px;
}
.schema span, .pending a { color: var(--text-2); white-space: nowrap; }
.schema b, .pending b { color: var(--text); font-size: 15px; margin-left: 3px; }
.schema .ico, .chevron { width: 13px; color: var(--text-3); }
.schema:hover span, .schema:hover .ico, .pending a:hover { color: var(--accent); }
.pending .attention { color: #b45a09; }
.shortcuts {
  display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px 10px;
  flex: 1; margin-bottom: 13px;
}
.shortcut {
  display: flex; align-items: center; gap: 10px; border: 1px solid var(--line); padding: 8px 11px;
  border-radius: 9px; transition: border-color .15s, background .15s;
}
.shortcut:hover { border-color: #c5b6fa; background: #faf9ff; }
.shortcut b { font-size: 13px; font-weight: 600; }
.shortcut small { display: block; color: var(--muted); font-size: 11.5px; margin-top: 2px; }
.chevron { margin-left: auto; }
.symbol { width: 32px; height: 32px; display: grid; place-items: center; flex: none; border-radius: 9px; }
.symbol .ico { width: 18px; height: 18px; }
.symbol.purple { background: #f1edff; color: #6843e0; }
.symbol.blue { background: #eaf2ff; color: #2565cd; }
.symbol.teal { background: #e3f7f4; color: #057e7d; }
.service { min-width: 0; padding: 10px 12px; border: 1px solid var(--line); border-radius: 9px; }
.service-top, .service-meta { display: flex; justify-content: space-between; align-items: baseline; gap: 6px; }
.service-top b { font-size: 12.5px; font-weight: 600; }
.state { white-space: nowrap; font-size: 11.5px; color: var(--muted); }
.state::before { display: inline-block; content: ''; width: 6px; height: 6px; border-radius: 50%; background: currentColor; margin-right: 5px; vertical-align: 2px; }
[data-status="UP"] .state { color: #138157; }
[data-status="DOWN"] { border-color: #f2cece; background: #fff8f8; }
[data-status="DOWN"] .state, .warn, .page-actions [role="alert"] { color: #bc3038; font-size: 12px; }
.service-meta { margin-top: 5px; font-size: 11.5px; color: var(--muted); line-height: 1.5; }
.service-meta span:first-child { overflow-wrap: anywhere; }
.service-meta .num { flex: none; white-space: nowrap; }
@container (max-width: 1030px) {
  .highlights { grid-template-columns: minmax(0, 1.13fr) minmax(0, 1fr); }
  .diagram { padding-inline: 10px; }
  .shortcut { padding-inline: 8px; gap: 7px; }
  .shortcuts { gap: 7px; }
  .service { padding-inline: 8px; }
  .service-top b { font-size: 12px; }
}
@container (max-width: 860px) {
  .highlights, .g2 { grid-template-columns: minmax(0, 1fr); }
  .health-list, .g4 { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
