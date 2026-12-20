<template>
  <!-- 质量中心页：展示质量评分、问题与规则管理，支持执行质量规则检查 -->
  <div class="page">
    <!-- 页头：标题说明、刷新按钮（loadAll）与执行质量检查按钮（runChecks） -->
    <div class="page-head">
      <div>
        <div class="page-title">质量中心</div>
        <div class="page-desc">围绕本体模型、实例图谱与知识库执行质量规则检查：覆盖点位设备挂载、电价方案唯一性、项目状态一致性、设备点号映射、工单来源合法性、术语同义词冲突与文档索引健康。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
        <button class="btn btn-sm btn-primary" :disabled="checking" @click="runChecks">{{ checking ? '检查中...' : '执行质量检查' }}</button>
      </div>
    </div>

    <!-- 质量 KPI 区：综合质量得分、质量规则数、待处理问题、已修复问题 -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">综合质量得分</div>
        <div class="kpi-value num" :style="{ color: scoreColor(stats.score) }">{{ stats.score ?? '—' }}<small>分</small></div>
        <div class="kpi-foot">{{ scoreComment(stats.score) }}</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">质量规则</div>
        <div class="kpi-value num">{{ stats.rules ?? rules.length }}<small>条</small></div>
        <div class="kpi-foot">启用 {{ rules.filter((r) => r.on).length }} 条</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">待处理问题</div>
        <div class="kpi-value num" style="color: #b87516">{{ stats.openIssues ?? '—' }}<small>条</small></div>
        <div class="kpi-foot">今日新增 {{ stats.todayIssues ?? 0 }} 条</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">已修复问题</div>
        <div class="kpi-value num" style="color: var(--green)">{{ stats.fixedIssues ?? '—' }}<small>条</small></div>
        <div class="kpi-foot">问题总量 {{ issues.length }} 条</div>
      </div>
    </div>

    <!-- 评分可视化区：仪表盘 + 各维度得分进度条，以及质量维度得分对比柱状图 -->
    <div class="grid g2 mb14">
      <div class="card">
        <div class="card-title">综合质量评分<span class="sub">按规则类别加权平均</span></div>
        <div class="grid g2" style="align-items: center">
          <ChartBox :option="gaugeOption" height="220px" />
          <div>
            <div v-for="d in dimensions" :key="d.name" style="margin-bottom: 13px">
              <div class="row-between mb12" style="margin-bottom: 5px">
                <span class="fs13 text-2">{{ d.name }}</span>
                <span class="bold" :style="{ color: scoreColor(d.score) }">{{ d.score }} 分</span>
              </div>
              <div class="bar-wrap"><i :style="{ width: Math.max(0, Math.min(100, Number(d.score) || 0)) + '%', background: barColor(d.score) }"></i></div>
            </div>
            <div v-if="!dimensions.length" class="empty">暂无维度评分</div>
          </div>
        </div>
      </div>
      <div class="card">
        <div class="card-title">质量维度得分对比<span class="sub">规则类别平均分</span></div>
        <ChartBox :option="dimensionOption" height="256px" />
      </div>
    </div>

    <!-- 主内容卡片：质量问题与质量规则两个标签页 -->
    <div class="card flush">
      <div class="tabs" style="margin: 0; padding: 0 14px">
        <div class="tab" :class="{ active: activeTab === 'issues' }" @click="activeTab = 'issues'">质量问题 <span class="muted">{{ issues.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'rules' }" @click="activeTab = 'rules'">质量规则 <span class="muted">{{ rules.length }}</span></div>
      </div>

      <div style="padding: 14px 16px">
        <!-- 质量问题标签页：按状态/级别筛选问题列表，支持流转处理状态（待处理→处理中→已修复/已忽略/重新打开） -->
        <template v-if="activeTab === 'issues'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <label>问题状态</label>
            <select v-model="issueStatusFilter" style="width: 140px" @change="loadIssues">
              <option value="all">全部</option>
              <option value="待处理">待处理</option>
              <option value="处理中">处理中</option>
              <option value="已修复">已修复</option>
              <option value="已忽略">已忽略</option>
            </select>
            <label>级别</label>
            <select v-model="issueLevelFilter" style="width: 110px">
              <option value="">全部</option>
              <option value="高">高</option>
              <option value="中">中</option>
              <option value="低">低</option>
            </select>
            <span style="flex: 1"></span>
            <span class="chip">当前筛选 {{ filteredIssues.length }} 条</span>
            <button class="btn btn-sm" @click="loadIssues">刷新问题</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>ID</th>
                  <th>命中规则</th>
                  <th>问题对象</th>
                  <th>问题描述</th>
                  <th>级别</th>
                  <th>状态</th>
                  <th>发现时间</th>
                  <th style="width: 230px">处理操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="i in filteredIssues" :key="i.id">
                  <td class="mono">{{ i.id }}</td>
                  <td><span class="tag">{{ i.ruleName }}</span></td>
                  <td class="bold" style="color: var(--text); max-width: 190px">{{ i.target }}</td>
                  <td style="max-width: 330px">{{ i.desc }}</td>
                  <td><span class="tag" :class="levelClass(i.level)">{{ i.level }}</span></td>
                  <td><span class="tag" :class="issueStatusClass(i.status)">{{ i.status }}</span></td>
                  <td class="fs12">{{ i.createdAt || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button v-if="i.status === '待处理'" class="btn btn-xs" @click="updateIssue(i, '处理中')">开始处理</button>
                      <button v-if="i.status !== '已修复' && i.status !== '已忽略'" class="btn btn-xs btn-green" @click="updateIssue(i, '已修复')">标记已修复</button>
                      <button v-if="i.status !== '已忽略' && i.status !== '已修复'" class="btn btn-xs" @click="updateIssue(i, '已忽略')">忽略</button>
                      <button v-if="i.status === '已修复' || i.status === '已忽略'" class="btn btn-xs" @click="updateIssue(i, '待处理')">重新打开</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!filteredIssues.length">
                  <td colspan="8"><div class="empty">暂无匹配的质量问题</div></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="note">质量问题按「规则名称 + 对象」去重，仅对未关闭的问题去重；修复后重新执行检查，若问题仍存在且状态为已修复/已忽略，将重新生成待处理问题。</div>
        </template>

        <!-- 质量规则标签页：规则列表，支持新增、编辑、启停切换与删除 -->
        <template v-if="activeTab === 'rules'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">质量规则可按类别（本体模型 / 图谱质量 / 知识库 / 业务数据）配置检查表达式、级别与启停状态。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openRuleModal()">＋ 新增质量规则</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>规则名称</th>
                  <th>类别</th>
                  <th>检查对象</th>
                  <th>检查表达式</th>
                  <th>级别</th>
                  <th>规则得分</th>
                  <th>启用</th>
                  <th>说明</th>
                  <th style="width: 150px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in rules" :key="r.id">
                  <td class="bold" style="color: var(--text)">{{ r.name }}</td>
                  <td><span class="tag blue">{{ r.category }}</span></td>
                  <td class="fs12">{{ targetTypeLabel(r.targetType) }}</td>
                  <td class="mono fs12" style="max-width: 280px; word-break: break-all">{{ r.expr || '—' }}</td>
                  <td><span class="tag" :class="levelClass(r.level)">{{ r.level }}</span></td>
                  <td>
                    <span class="bold" :style="{ color: scoreColor(r.score || 100) }">{{ r.score ?? '—' }}</span>
                  </td>
                  <td>
                    <button class="btn btn-xs" :class="r.on ? 'btn-green' : ''" @click="toggleRule(r)">{{ r.on ? '已启用' : '已停用' }}</button>
                  </td>
                  <td style="max-width: 220px">{{ r.desc || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openRuleModal(r)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeRule(r)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!rules.length">
                  <td colspan="9"><div class="empty">暂无质量规则</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </div>
    </div>

    <!-- 质量规则新增/编辑弹窗：提交调用 submitRule（POST 新增 / PUT 更新） -->
    <Modal v-model="ruleModal" :title="ruleForm.id ? '编辑质量规则' : '新增质量规则'" width="wide">
      <div class="form-grid">
        <div class="field"><label>规则名称 *</label><input v-model="ruleForm.name" class="txt" /></div>
        <div class="field">
          <label>规则类别</label>
          <select v-model="ruleForm.category">
            <option>本体模型</option><option>图谱质量</option><option>知识库</option><option>业务数据</option>
          </select>
        </div>
        <div class="field">
          <label>检查对象</label>
          <select v-model="ruleForm.targetType">
            <option value="object">本体对象</option>
            <option value="relation">对象关系</option>
            <option value="instance">图谱实例</option>
            <option value="document">知识文档</option>
          </select>
        </div>
        <div class="field">
          <label>问题级别</label>
          <select v-model="ruleForm.level"><option>高</option><option>中</option><option>低</option></select>
        </div>
        <div class="field full"><label>检查表达式</label><input v-model="ruleForm.expr" class="txt mono" placeholder="如 Site.mount Device / unique(PricePlan.siteId+month)" /></div>
        <div class="field full"><label>说明</label><input v-model="ruleForm.desc" class="txt" /></div>
        <div class="field"><label>启用</label><label class="row" style="height: 32px"><input v-model="ruleForm.on" type="checkbox" class="checkbox" /> 启用该质量规则</label></div>
      </div>
      <template #footer>
        <button class="btn" @click="ruleModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitRule">保存</button>
      </template>
    </Modal>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import ChartBox from '../components/ChartBox.vue'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'

/** 页面数据加载中标记 */
const loading = ref(false)
/** 弹窗表单提交中标记 */
const busy = ref(false)
/** 质量检查执行中标记（调用 /api/quality/run 期间禁用按钮） */
const checking = ref(false)
/** 当前激活标签页：issues（质量问题）/ rules（质量规则） */
const activeTab = ref('issues')

/** 质量统计数据（GET /api/quality/stats 返回：score、rules、openIssues、todayIssues、fixedIssues、dimensions） */
const stats = ref<any>({})
/** 质量问题列表（GET /api/quality/issues） */
const issues = ref<any[]>([])
/** 质量规则列表（GET /api/quality/rules） */
const rules = ref<any[]>([])
/** 各质量维度得分（来源于 stats.dimensions） */
const dimensions = ref<any[]>([])
/** 问题状态筛选：all / 待处理 / 处理中 / 已修复 / 已忽略 */
const issueStatusFilter = ref('all')
/** 问题级别本地筛选：空 / 高 / 中 / 低 */
const issueLevelFilter = ref('')

/**
 * 质量问题前端过滤结果：
 * 状态筛选在前端再次过滤（loadIssues 请求时已按状态查询，此处保证一致性），
 * 级别筛选纯前端执行。
 */
const filteredIssues = computed(() => {
  return issues.value.filter((i) => {
    if (issueStatusFilter.value !== 'all' && i.status !== issueStatusFilter.value) return false
    if (issueLevelFilter.value && i.level !== issueLevelFilter.value) return false
    return true
  })
})

/** 根据得分返回颜色：≥90 绿色，≥75 黄色，其余红色 */
function scoreColor(score: any) {
  const n = Number(score || 0)
  if (n >= 90) return 'var(--green)'
  if (n >= 75) return 'var(--yellow)'
  return 'var(--red)'
}
/** 根据得分返回维度进度条渐变色：≥90 绿色，≥75 黄色，其余红色 */
function barColor(score: any) {
  const n = Number(score || 0)
  if (n >= 90) return 'linear-gradient(90deg, #34c38f, #22a06b)'
  if (n >= 75) return 'linear-gradient(90deg, #f6c25b, #f2a93b)'
  return 'linear-gradient(90deg, #f07b7e, #e5484d)'
}
/** 根据得分返回质量评价文案（≥90 良好，≥75 建议修复，其余优先处理高风险项） */
function scoreComment(score: any) {
  const n = Number(score || 0)
  if (n >= 90) return '质量良好，保持当前治理节奏'
  if (n >= 75) return '存在待处理问题，建议尽快修复'
  return '质量问题较多，建议优先处理高风险项'
}
/** 将问题级别（高/中/低，或 error/warn）映射为标签样式类名 */
function levelClass(level: string) {
  if (level === '高' || level === 'error') return 'red'
  if (level === '中' || level === 'warn') return 'yellow'
  return 'gray'
}
/** 将问题状态映射为标签样式类名：待处理红 / 处理中黄 / 已修复绿 / 其他灰 */
function issueStatusClass(status: string) {
  if (status === '待处理') return 'red'
  if (status === '处理中') return 'yellow'
  if (status === '已修复') return 'green'
  return 'gray'
}
/** 将规则检查对象类型编码（object/relation/instance/document）转换为中文名称 */
function targetTypeLabel(t: string) {
  const map: Record<string, string> = { object: '本体对象', relation: '对象关系', instance: '图谱实例', document: '知识文档' }
  return map[t] || t || '—'
}

/** 综合质量评分仪表盘配置：取 stats.score（0~100）绘制环形进度仪表盘 */
const gaugeOption = computed(() => {
  const value = Number(stats.value.score ?? 0)
  return {
    series: [
      {
        type: 'gauge',
        startAngle: 210,
        endAngle: -30,
        min: 0,
        max: 100,
        radius: '92%',
        center: ['50%', '56%'],
        progress: { show: true, width: 16, itemStyle: { color: '#7C5CFC' } },
        axisLine: { lineStyle: { width: 16, color: [[1, '#EEEAFB']] } },
        axisTick: { show: false },
        splitLine: { show: false },
        axisLabel: { show: false },
        pointer: { show: false },
        anchor: { show: false },
        title: { show: false },
        detail: {
          valueAnimation: true,
          formatter: '{value}',
          fontSize: 38,
          fontWeight: 800,
          color: '#1F2733',
          offsetCenter: [0, '8%'],
        },
        data: [{ value }],
      },
    ],
  }
})

/** 质量维度得分对比横向柱状图配置：反转维度顺序，按得分区间着色（绿/黄/红） */
const dimensionOption = computed(() => {
  const list = dimensions.value || []
  const reversed = [...list].reverse()
  return {
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
    grid: { left: 96, right: 44, top: 16, bottom: 24 },
    xAxis: { type: 'value', min: 0, max: 100, splitLine: { lineStyle: { color: '#F2F0F8' } }, axisLabel: { fontSize: 10.5, color: '#8A94A6' } },
    yAxis: { type: 'category', data: reversed.map((d: any) => d.name), axisLine: { show: false }, axisTick: { show: false }, axisLabel: { fontSize: 11, color: '#5A6675' } },
    series: [
      {
        type: 'bar',
        barWidth: 16,
        label: { show: true, position: 'right', fontSize: 11, color: '#5A6675', formatter: '{c} 分' },
        data: reversed.map((d: any) => {
          const s = Number(d.score || 0)
          return {
            value: s,
            itemStyle: { color: s >= 90 ? '#22A06B' : s >= 75 ? '#F2A93B' : '#E5484D', borderRadius: [0, 7, 7, 0] },
          }
        }),
      },
    ],
  }
})

/**
 * 加载质量问题列表。
 * 当筛选状态非 all 时携带 status 参数调用 GET /api/quality/issues，否则拉取全部问题。
 */
async function loadIssues() {
  const params: any = {}
  if (issueStatusFilter.value && issueStatusFilter.value !== 'all') params.status = issueStatusFilter.value
  issues.value = (await http.get('/api/quality/issues', params)) || []
}

/**
 * 加载质量统计数据。
 * 调用 GET /api/quality/stats 更新 stats，并同步提取 dimensions 供维度图表使用。
 */
async function loadStats() {
  stats.value = (await http.get('/api/quality/stats')) || {}
  dimensions.value = stats.value.dimensions || []
}

/**
 * 加载质量规则列表（GET /api/quality/rules）。
 */
async function loadRules() {
  rules.value = (await http.get('/api/quality/rules')) || []
}

/**
 * 加载质量中心全部数据。
 * 并发执行 loadStats / loadIssues / loadRules，使用 Promise.allSettled 容错，
 * 任一失败提示「部分质量数据加载失败」。
 */
async function loadAll() {
  loading.value = true
  try {
    const res = await Promise.allSettled([loadStats(), loadIssues(), loadRules()])
    if (res.some((r) => r.status === 'rejected')) ElMessage.error('部分质量数据加载失败')
  } finally {
    loading.value = false
  }
}

/**
 * 执行质量规则检查。
 * 调用 POST /api/quality/run 触发后端按规则扫描并生成/去重问题，
 * 成功后提示综合得分、检查规则数、新增问题数与待处理数，刷新全部数据并切到「质量问题」标签页。
 */
async function runChecks() {
  checking.value = true
  try {
    const res = await http.post('/api/quality/run', {})
    ElMessage.success(`质量检查完成：综合得分 ${res?.score ?? '—'}，检查规则 ${res?.checkedRules ?? 0} 条，新增问题 ${res?.issuesCreated ?? 0} 条，待处理 ${res?.openIssues ?? 0} 条`)
    await loadAll()
    activeTab.value = 'issues'
  } catch (e: any) {
    ElMessage.error(e?.message || '质量检查执行失败')
  } finally {
    checking.value = false
  }
}

/**
 * 更新质量问题状态。
 * 调用 PUT /api/quality/issues/:id 提交 { status }，成功后提示并并发刷新问题、统计与规则数据。
 * @param i      问题记录
 * @param status 目标状态（处理中 / 已修复 / 已忽略 / 待处理）
 */
async function updateIssue(i: any, status: string) {
  try {
    await http.put(`/api/quality/issues/${i.id}`, { status })
    ElMessage.success(`问题状态已更新为「${status}」`)
    await Promise.all([loadIssues(), loadStats(), loadRules()])
  } catch (e: any) {
    ElMessage.error(e?.message || '状态更新失败')
  }
}

// 规则 CRUD
/** 质量规则弹窗显隐状态 */
const ruleModal = ref(false)
/** 质量规则表单数据：id=0 表示新增，非 0 表示编辑 */
const ruleForm = reactive<any>({ id: 0, name: '', category: '本体模型', targetType: 'instance', expr: '', level: '中', on: true, desc: '' })

/**
 * 打开质量规则弹窗：传入规则对象为编辑态并回填，否则为新增态（默认启用、级别「中」）。
 * @param r 可选，待编辑的规则记录
 */
function openRuleModal(r?: any) {
  Object.assign(ruleForm, {
    id: r?.id || 0,
    name: r?.name || '',
    category: r?.category || '本体模型',
    targetType: r?.targetType || 'instance',
    expr: r?.expr || '',
    level: r?.level || '中',
    on: r ? !!r.on : true,
    desc: r?.desc || '',
  })
  ruleModal.value = true
}

/**
 * 提交质量规则表单。
 * 校验规则名称非空 → 按 id 新增（POST /api/quality/rules）或更新（PUT /api/quality/rules/:id）
 * → 成功后关闭弹窗并刷新规则与统计。
 */
async function submitRule() {
  if (!ruleForm.name.trim()) {
    ElMessage.warning('请填写质量规则名称')
    return
  }
  busy.value = true
  try {
    if (ruleForm.id) await http.put(`/api/quality/rules/${ruleForm.id}`, { ...ruleForm })
    else await http.post('/api/quality/rules', { ...ruleForm })
    ElMessage.success('质量规则已保存')
    ruleModal.value = false
    await Promise.all([loadRules(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 切换质量规则启停状态。
 * 调用 POST /api/quality/rules/:id/toggle，成功后刷新规则与统计。
 * @param r 目标规则
 */
async function toggleRule(r: any) {
  try {
    await http.post(`/api/quality/rules/${r.id}/toggle`, {})
    await Promise.all([loadRules(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || '操作失败')
  }
}

/**
 * 删除质量规则：二次确认后调用 DELETE /api/quality/rules/:id，成功后刷新规则与统计。
 * @param r 目标规则
 */
async function removeRule(r: any) {
  try {
    await ElMessageBox.confirm(`确认删除质量规则「${r.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/quality/rules/${r.id}`)
    ElMessage.success('已删除')
    await Promise.all([loadRules(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 页面挂载后加载质量中心全部数据
onMounted(loadAll)
</script>
