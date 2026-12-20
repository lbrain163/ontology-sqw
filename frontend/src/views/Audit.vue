<template>
  <!-- 运营与审计页：汇总运营 KPI、调用趋势、动作分布与操作审计日志 -->
  <div class="page">
    <!-- 页头：标题说明与刷新按钮（调用 loadAll 重新加载统计、趋势与日志） -->
    <div class="page-head">
      <div>
        <div class="page-title">运营与审计</div>
        <div class="page-desc">汇总平台问答调用、Agent 工作流运行与用户活跃情况，并基于 audit_log 记录所有写操作审计轨迹（操作人、动作、对象、结果、TraceId、IP），支持关键词与结果筛选。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
      </div>
    </div>

    <!-- 运营 KPI 区：今日问答、今日 Agent 运行、今日活跃用户、今日异常操作 -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">今日问答</div>
        <div class="kpi-value num">{{ formatNum(stats.todayQa) }}<small>次</small></div>
        <div class="kpi-foot">累计问答 {{ formatNum(stats.totalQa) }} 次</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">今日 Agent 运行</div>
        <div class="kpi-value num">{{ formatNum(stats.agentRuns) }}<small>次</small></div>
        <div class="kpi-foot">累计运行 {{ formatNum(stats.totalRuns) }} 次</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">今日活跃用户</div>
        <div class="kpi-value num">{{ formatNum(stats.activeUsers) }}<small>人</small></div>
        <div class="kpi-foot">平台账号总数 {{ stats.totalUsers ?? '—' }} 个</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">今日异常操作</div>
        <div class="kpi-value num" :style="{ color: Number(stats.alerts || 0) > 0 ? 'var(--red)' : 'var(--green)' }">{{ stats.alerts ?? '—' }}<small>次</small></div>
        <div class="kpi-foot">审计结果标记为「失败」的操作</div>
      </div>
    </div>

    <!-- 图表区：近 7 日知识问答与 Agent 运行趋势折线图 + 当前筛选日志的审计动作分布 TOP8 -->
    <div class="grid g2 mb14">
      <div class="card">
        <div class="card-title">近 7 日调用趋势<span class="sub">知识问答 vs Agent 运行</span></div>
        <ChartBox :option="trendOption" height="250px" />
      </div>
      <div class="card">
        <div class="card-title">审计动作分布<span class="sub">按当前筛选日志统计 TOP8</span></div>
        <ChartBox v-if="actionStats.length" :option="actionOption" height="250px" />
        <div v-else class="empty" style="padding: 80px 10px">暂无可统计的审计日志</div>
      </div>
    </div>

    <!-- 操作审计日志区：筛选栏（关键词 / 结果 / 条数）+ 日志明细表格 -->
    <div class="card flush">
      <div style="padding: 14px 16px 0">
        <div class="card-title" style="margin-bottom: 10px">
          <span>操作审计日志</span>
          <span class="sub">共展示 {{ logs.length }} 条 · 最新在前</span>
        </div>
        <!-- 日志筛选栏：关键词回车查询、结果与条数下拉变化即查询 -->
        <div class="filter-bar" style="margin-bottom: 12px">
          <input v-model="filters.keyword" class="txt w280" placeholder="搜索动作 / 目标 / 操作人 / TraceId" @keydown.enter="loadLogs" />
          <label>结果</label>
          <select v-model="filters.result" style="width: 110px" @change="loadLogs">
            <option value="">全部</option>
            <option value="成功">成功</option>
            <option value="失败">失败</option>
          </select>
          <label>条数</label>
          <select v-model.number="filters.limit" style="width: 90px" @change="loadLogs">
            <option :value="50">50</option>
            <option :value="100">100</option>
            <option :value="200">200</option>
          </select>
          <button class="btn btn-sm btn-primary" @click="loadLogs">查询</button>
          <button class="btn btn-sm" @click="resetFilters">重置</button>
        </div>
      </div>
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>时间</th>
              <th>操作人</th>
              <th>动作</th>
              <th>对象</th>
              <th>结果</th>
              <th>详情</th>
              <th>TraceId</th>
              <th>IP</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="l in logs" :key="l.id">
              <td class="fs12 mono">{{ l.created_at }}</td>
              <td>
                <span class="bold" style="color: var(--text)">{{ l.username || '系统' }}</span>
                <span class="muted fs12"> #{{ l.user_id }}</span>
              </td>
              <td>{{ l.action }}</td>
              <td style="max-width: 190px">{{ l.target || '—' }}</td>
              <td><span class="tag" :class="l.result === '成功' ? 'green' : 'red'">{{ l.result }}</span></td>
              <td style="max-width: 280px">{{ l.detail || '—' }}</td>
              <td class="mono fs12 muted" style="max-width: 150px; word-break: break-all">{{ l.trace_id }}</td>
              <td class="mono fs12">{{ l.ip || '—' }}</td>
            </tr>
            <tr v-if="!logs.length">
              <td colspan="8"><div class="empty">{{ loading ? '加载中...' : '暂无匹配的审计日志' }}</div></td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import ChartBox from '../components/ChartBox.vue'
import { http } from '../utils/http'

/** 数据加载中标记 */
const loading = ref(false)
/** 运营统计指标（GET /api/audit/stats 返回：todayQa、totalQa、agentRuns、totalRuns、activeUsers、totalUsers、alerts） */
const stats = ref<any>({})
/** 近 7 日调用趋势数据（GET /api/audit/trend 返回：labels、qaSeries、agentSeries） */
const trend = ref<any>({ labels: [], qaSeries: [], agentSeries: [] })
/** 当前筛选条件下的审计日志列表 */
const logs = ref<any[]>([])
/** 日志筛选条件：关键词、结果（成功/失败/空）、展示条数（默认 100） */
const filters = reactive<any>({ keyword: '', result: '', limit: 100 })

/** 数字格式化：空值返回「—」，可转数字则按 zh-CN 千分位展示 */
function formatNum(v: any) {
  if (v === undefined || v === null) return '—'
  const n = Number(v)
  return Number.isNaN(n) ? String(v) : n.toLocaleString('zh-CN')
}

/** 近 7 日调用趋势折线图配置：知识问答（qaSeries）与 Agent 运行（agentSeries）双折线 */
const trendOption = computed(() => {
  const t = trend.value || {}
  return {
    color: ['#7C5CFC', '#2E7CF6'],
    tooltip: { trigger: 'axis' },
    legend: { top: 0, right: 0, icon: 'roundRect', itemWidth: 10, itemHeight: 6, textStyle: { fontSize: 11, color: '#5A6675' } },
    grid: { left: 46, right: 16, top: 34, bottom: 26 },
    xAxis: { type: 'category', data: t.labels || [], boundaryGap: false, axisLine: { lineStyle: { color: '#E9E6F5' } }, axisLabel: { fontSize: 10.5, color: '#8A94A6' } },
    yAxis: { type: 'value', splitLine: { lineStyle: { color: '#F2F0F8' } }, axisLabel: { fontSize: 10.5, color: '#8A94A6' } },
    series: [
      { name: '知识问答', type: 'line', smooth: true, symbolSize: 5, data: t.qaSeries || [], areaStyle: { opacity: 0.1 } },
      { name: 'Agent 运行', type: 'line', smooth: true, symbolSize: 5, data: t.agentSeries || [], areaStyle: { opacity: 0.08 } },
    ],
  }
})

/**
 * 审计动作分布统计：基于当前日志列表按 action 聚合计数，按数量降序取前 8 项。
 */
const actionStats = computed(() => {
  const map = new Map<string, number>()
  logs.value.forEach((l) => {
    const key = l.action || '未知动作'
    map.set(key, (map.get(key) || 0) + 1)
  })
  return Array.from(map.entries())
    .map(([name, value]) => ({ name, value }))
    .sort((a, b) => b.value - a.value)
    .slice(0, 8)
})

/** 审计动作分布横向柱状图配置：反转数据顺序使最高频动作显示在最上方 */
const actionOption = computed(() => {
  const list = [...actionStats.value].reverse()
  return {
    color: ['#7C5CFC', '#2E7CF6', '#22A06B', '#F2A93B', '#0EA5A5', '#E5484D', '#5B7CFA', '#B87516'],
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
    grid: { left: 140, right: 34, top: 12, bottom: 22 },
    xAxis: { type: 'value', splitLine: { lineStyle: { color: '#F2F0F8' } }, axisLabel: { fontSize: 10.5, color: '#8A94A6' } },
    yAxis: { type: 'category', data: list.map((d) => d.name), axisLine: { show: false }, axisTick: { show: false }, axisLabel: { fontSize: 11, color: '#5A6675', width: 126, overflow: 'truncate' } },
    series: [
      {
        type: 'bar',
        barWidth: 12,
        itemStyle: { color: '#7C5CFC', borderRadius: [0, 6, 6, 0] },
        label: { show: true, position: 'right', fontSize: 10.5, color: '#5A6675' },
        data: list.map((d) => d.value),
      },
    ],
  }
})

/**
 * 加载操作审计日志。
 * 根据 filters 组装查询参数（limit 必传，keyword / result 仅在填写时传递），
 * 调用 GET /api/audit/logs 并更新 logs 列表。
 */
async function loadLogs() {
  const params: any = { limit: filters.limit }
  if (filters.keyword.trim()) params.keyword = filters.keyword.trim()
  if (filters.result) params.result = filters.result
  logs.value = (await http.get('/api/audit/logs', params)) || []
}

/**
 * 加载审计页全部数据。
 * 并发请求运营统计（/api/audit/stats）、近 7 日趋势（/api/audit/trend?days=7）与审计日志（loadLogs），
 * 使用 Promise.allSettled 容错：部分失败时提示「部分审计数据加载失败」，其余数据仍正常展示。
 */
async function loadAll() {
  loading.value = true
  try {
    const res = await Promise.allSettled([
      http.get('/api/audit/stats'),
      http.get('/api/audit/trend', { days: 7 }),
      loadLogs(),
    ])
    if (res[0].status === 'fulfilled') stats.value = res[0].value || {}
    if (res[1].status === 'fulfilled') trend.value = res[1].value || { labels: [], qaSeries: [], agentSeries: [] }
    if (res.some((r) => r.status === 'rejected')) ElMessage.error('部分审计数据加载失败')
  } finally {
    loading.value = false
  }
}

/**
 * 重置日志筛选条件为默认值（关键词为空、结果为全部、条数 100）并重新查询日志。
 */
function resetFilters() {
  filters.keyword = ''
  filters.result = ''
  filters.limit = 100
  loadLogs()
}

// 页面挂载后加载全部审计数据
onMounted(loadAll)
</script>
