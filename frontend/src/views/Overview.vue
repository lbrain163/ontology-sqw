<template>
  <!-- 平台总览页：展示核心 KPI、服务健康、业务主干与图表、快速入口与最新动态 -->
  <div class="page">
    <!-- 页头：标题、说明与刷新按钮（调用 load 重新拉取总览与健康数据） -->
    <div class="page-head">
      <div>
        <div class="page-title">平台总览</div>
        <div class="page-desc">以本体为基座、以 Agent 为入口，贯通能源运营「点位—设备—项目—客户」全链路知识资产。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="load">{{ loading ? '刷新中...' : '刷新数据' }}</button>
      </div>
    </div>

    <!-- KPI 指标区：本体对象类型、图谱三元组、知识库文档、Agent 月调用 -->
    <div class="grid g4">
      <div class="kpi">
        <div class="kpi-label">本体对象类型</div>
        <div class="kpi-value num">{{ kpi.objectTypes ?? '—' }}<small>类</small></div>
        <div class="kpi-foot"><span class="up">▲ 实时</span><span>当前版本 {{ overview?.kpi?.currentVersion || 'V1.4' }} · {{ kpi.relations ?? 0 }} 条关系</span></div>
      </div>
      <div class="kpi">
        <div class="kpi-label">图谱三元组</div>
        <div class="kpi-value num">{{ formatNum(kpi.triples) }}<small>条</small></div>
        <div class="kpi-foot"><span>实例节点 {{ kpi.instances ?? 0 }} 个 · 覆盖 6 类能源形态</span></div>
      </div>
      <div class="kpi">
        <div class="kpi-label">知识库文档</div>
        <div class="kpi-value num">{{ kpi.docs ?? '—' }}<small>份</small></div>
        <div class="kpi-foot"><span class="up">▲ {{ formatNum(kpi.chunks) }}</span><span>知识切片总量</span></div>
      </div>
      <div class="kpi">
        <div class="kpi-label">Agent 月调用</div>
        <div class="kpi-value num">{{ formatNum(overview?.stats?.agentRuns) }}<small>次</small></div>
        <div class="kpi-foot"><span class="up">▲ +18.6%</span><span>智能体 {{ kpi.agents ?? 0 }} 个 · 应用 {{ kpi.apps ?? 0 }} 个</span></div>
      </div>
    </div>

    <!-- 核心服务健康探测卡片：展示 /api/health 返回的 MySQL/Redis/Fuseki 等组件状态与耗时 -->
    <div class="card mt14">
      <div class="card-title">
        <span>核心服务真实健康探测</span>
        <span class="sub">{{ health?.time || '' }} · 状态：{{ health?.status || '—' }}</span>
      </div>
      <div v-if="health?.components?.length" class="health-list">
        <div v-for="c in health.components" :key="c.name" class="health-item" :class="{ down: c.status !== 'UP' }">
          <div class="health-top">
            <span class="health-name">{{ c.label || c.name }}</span>
            <span class="tag" :class="c.status === 'UP' ? 'green' : 'red'">{{ c.status === 'UP' ? 'UP' : 'DOWN' }}</span>
          </div>
          <div class="health-detail">{{ c.detail || '' }}</div>
          <div class="health-detail" style="margin-top: 4px">耗时 {{ c.latencyMs }} ms</div>
        </div>
      </div>
      <div v-else class="empty">{{ loading ? '正在探测核心组件...' : '暂无探测结果，请点击刷新数据' }}</div>
      <div class="note">以上状态由后端 /api/health 实时聚合探测 MySQL、Redis、Fuseki、pgvector、MinIO、Tika 与 ai-service 返回。</div>
    </div>

    <!-- 业务主干与图表区：业务链路卡片 + 能源形态饼图 + 知识资产趋势 + Agent 调用 TOP5 -->
    <div class="grid g2 mt14">
      <div class="card">
        <div class="card-title">能源业务主干（本体驱动）<span class="sub">点击节点进入图谱探索</span></div>
        <div class="flow-chain">
          <div class="flow-step" @click="go('/graph')">点位<small>空间锚点</small></div>
          <span class="flow-arr">挂载 →</span>
          <div class="flow-step" @click="go('/graph')">设备<small>采集与控制</small></div>
          <span class="flow-arr">特化 →</span>
          <div class="flow-step" @click="go('/graph')">多能设备<small>光储油充换备</small></div>
          <span class="flow-arr">组织 →</span>
          <div class="flow-step" @click="go('/graph')">项目<small>可运营场景</small></div>
          <span class="flow-arr">服务 →</span>
          <div class="flow-step" @click="go('/graph')">客户<small>租户与行业</small></div>
        </div>
        <div class="note">本体约束：点位包含设备，设备特化为光伏/储能/油机/换电柜/充电桩/备电设备；项目关联点位与指标，并向客户交付服务。</div>
      </div>
      <div class="card">
        <div class="card-title">六类能源形态覆盖<span class="sub">基于实例层设备统计</span></div>
        <ChartBox :option="energyOption" height="230px" />
      </div>
      <div class="card">
        <div class="card-title">知识资产增长趋势<span class="sub">近 6 个月 · 本体 / 文档 / 三元组</span></div>
        <ChartBox :option="growthOption" height="250px" />
      </div>
      <div class="card">
        <div class="card-title">Agent 应用调用 TOP5<span class="sub">累计调用</span></div>
        <ChartBox :option="agentsOption" height="250px" />
      </div>
    </div>

    <!-- 底部区：快速开始入口（含待处理事项统计）与最新动态（操作审计记录） -->
    <div class="grid g2 mt14">
      <div class="card">
        <div class="card-title">快速开始</div>
        <div class="row wrap">
          <button class="btn btn-primary btn-sm" @click="go('/ontology')">＋ 新建本体模型</button>
          <button class="btn btn-sm" @click="go('/graph')">探索知识图谱</button>
          <button class="btn btn-sm" @click="go('/workbench')">配置 Agent</button>
          <button class="btn btn-sm" @click="go('/kb')">管理知识库</button>
          <button class="btn btn-sm" @click="go('/qa')">开始智能问答</button>
        </div>
        <div class="note">
          当前待处理：{{ kpi.pendingApprovals ?? 0 }} 条人工审核待办 · {{ kpi.pendingCandidates ?? 0 }} 条抽取候选待复核 · 质量评分 {{ kpi.qualityScore ?? '—' }}。
        </div>
      </div>
      <div class="card">
        <div class="card-title">最新动态<span class="sub">操作审计实时记录</span></div>
        <div v-if="overview?.feed?.length">
          <div v-for="f in overview.feed" :key="f.id" class="list-row">
            <span class="tag" :class="f.result === '成功' ? 'green' : 'red'">{{ f.result }}</span>
            <div class="grow">
              <div class="ellipsis"><b>{{ f.username }}</b> {{ f.action }} <span class="muted">{{ f.target }}</span></div>
              <div class="fs12 muted">{{ f.created_at }}</div>
            </div>
          </div>
        </div>
        <div v-else class="empty">{{ loading ? '加载中...' : '暂无动态' }}</div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import ChartBox from '../components/ChartBox.vue'
import { http } from '../utils/http'

const router = useRouter()
/** 总览聚合数据（GET /api/overview 返回：kpi、stats、health 相关、energyMix、trend、topAgents、feed 等） */
const overview = ref<any>(null)
/** 核心服务健康探测结果（GET /api/health 返回：status、time、components） */
const health = ref<any>(null)
/** 数据加载中标记 */
const loading = ref(false)

/** 总览 KPI 数据快捷访问，未加载时返回空对象避免模板取值报错 */
const kpi = computed(() => overview.value?.kpi || {})

/** 图表统一配色方案 */
const colors = ['#7C5CFC', '#2E7CF6', '#22A06B', '#F2A93B', '#0EA5A5', '#E5484D']

/** 六类能源形态覆盖环形图配置：基于 overview.energyMix 数据生成饼图 */
const energyOption = computed(() => {
  const data = overview.value?.energyMix || []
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
        data: data.map((d: any) => ({ name: d.name, value: d.value })),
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
    grid: { left: 100, right: 26, top: 8, bottom: 20 },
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

/**
 * 数字格式化：空值返回「—」，可转为数字时按 zh-CN 千分位格式化，否则原样返回。
 */
function formatNum(v: any) {
  if (v === undefined || v === null) return '—'
  const n = Number(v)
  if (Number.isNaN(n)) return String(v)
  return n.toLocaleString('zh-CN')
}

/**
 * 页面跳转。
 * @param path 目标路由路径
 */
function go(path: string) {
  router.push(path)
}

/**
 * 加载总览页面数据。
 * 并发请求 GET /api/overview（总览聚合）与 GET /api/health（健康探测），
 * 使用 Promise.allSettled 保证任一接口失败不影响另一接口数据展示（失败时保留旧值）。
 */
async function load() {
  loading.value = true
  const [o, h] = await Promise.allSettled([http.get('/api/overview'), http.get('/api/health')])
  if (o.status === 'fulfilled') overview.value = o.value
  if (h.status === 'fulfilled') health.value = h.value
  loading.value = false
}

// 页面挂载后立即加载总览数据
onMounted(load)
</script>
