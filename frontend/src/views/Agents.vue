<template>
  <div class="page">
    <!-- 页面头部：标题说明 + 刷新 / 新建智能体按钮 -->
    <div class="page-head">
      <div>
        <div class="page-title">业务智能体</div>
        <div class="page-desc">面向能源运营场景沉淀业务智能体：设备健康诊断、光伏发电预测、储能运行策略、智能调度、结算稽核与知识问答，支持工具调用、Skills 注入、MCP 工具接入与会话持久化。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
        <button class="btn btn-sm btn-primary" @click="openAgentModal()">＋ 新建智能体</button>
      </div>
    </div>

    <!-- 顶部 KPI 概览：智能体总数/覆盖类别、运行中数量、累计调用次数、最高调用智能体 -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">业务智能体</div>
        <div class="kpi-value num">{{ agents.length }}<small>个</small></div>
        <div class="kpi-foot">覆盖 {{ categoryCount }} 个业务类别</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">运行中</div>
        <div class="kpi-value num" style="color: var(--green)">{{ runningCount }}<small>个</small></div>
        <div class="kpi-foot">停用 {{ agents.length - runningCount }} 个</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">累计调用</div>
        <div class="kpi-value num">{{ formatNum(totalCalls) }}<small>次</small></div>
        <div class="kpi-foot">含演示基线调用数据</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">最高调用智能体</div>
        <div class="kpi-value" style="font-size: 17px; padding-top: 7px">{{ topAgent?.name || '—' }}</div>
        <div class="kpi-foot">累计 {{ formatNum(topAgent?.callCount) }} 次</div>
      </div>
    </div>

    <!-- 筛选栏：按业务类别筛选、按名称/描述关键字搜索，并展示过滤后的智能体数量 -->
    <div class="filter-bar">
      <label>业务类别</label>
      <select v-model="categoryFilter" style="width: 130px">
        <option value="">全部类别</option>
        <option v-for="c in categories" :key="c" :value="c">{{ c }}</option>
      </select>
      <input v-model="keyword" class="txt w220" placeholder="搜索智能体名称 / 描述" />
      <span style="flex: 1"></span>
      <span class="chip">共 {{ filteredAgents.length }} 个智能体</span>
    </div>

    <!-- 智能体卡片列表：展示图标/名称/类别/状态/工具数/Skills 数/调用次数/提示词/绑定信息，
         编排型智能体（agentKind=workflow）额外展示编排版本标签；支持开始对话（仅运行中可用）、编辑、删除 -->
    <div class="grid g3">
      <div v-for="a in filteredAgents" :key="a.id" class="agent-card">
        <div class="row-between">
          <div class="row">
            <div class="agent-icon" :style="{ backgroundColor: a.color || '#7C5CFC' }">{{ a.icon || a.name?.slice(0, 1) }}</div>
            <div>
              <div class="bold" style="color: var(--text)">{{ a.name }}</div>
              <div class="row wrap mt8" style="gap: 5px">
                <span class="tag">{{ a.category }}</span>
                <span v-if="a.agentKind === 'workflow'" class="tag blue">编排应用 {{ a.workflowVersion || '' }}</span>
                <span class="tag" :class="a.status === '运行中' ? 'green' : 'gray'">{{ a.status }}</span>
                <span class="tag blue">{{ (a.tools || []).length || '默认' }} 工具</span>
                <span class="tag cyan">{{ (a.skills || []).length || '全部' }} Skills</span>
              </div>
            </div>
          </div>
          <div style="text-align: right">
            <div class="fs12 muted">累计调用</div>
            <div class="bold num" style="color: var(--primary); font-size: 16px">{{ formatNum(a.callCount) }}</div>
          </div>
        </div>
        <div class="agent-desc">{{ a.desc || '暂无描述' }}</div>
        <div class="fs12 muted ellipsis" :title="a.systemPrompt">提示词：{{ a.systemPrompt || '—' }}</div>
        <div class="fs12 muted ellipsis">
          <template v-if="a.agentKind === 'workflow'">编排版本：{{ a.workflowVersion || '—' }} · 节点图由 AI 工作台发布</template>
          <template v-else>绑定：{{ (a.spaceIds || []).length ? `${a.spaceIds.length} 个知识空间` : '全部知识空间' }} · {{ a.model || '默认模型' }} · {{ (a.mcpIds || []).length }} 个 MCP</template>
        </div>
        <div class="row-between">
          <button class="btn btn-sm btn-primary" :disabled="a.status !== '运行中'" @click="openChat(a)">开始对话</button>
          <div class="row">
            <button class="btn btn-sm" @click="openAgentModal(a)">编辑</button>
            <button class="btn btn-sm btn-danger" @click="removeAgent(a)">删除</button>
          </div>
        </div>
      </div>
    </div>
    <div v-if="!filteredAgents.length" class="card mt14">
      <div class="empty">{{ loading ? '加载中...' : '暂无匹配的业务智能体' }}</div>
    </div>

    <!-- 智能体编辑弹窗：基础信息、模型/TopK/知识空间/提示词、工具/Skills/MCP 服务勾选；
         若为工作流编排发布的智能体，顶部提示模型与工具等作为编排节点默认参数 -->
    <Modal v-model="agentModal" :title="agentForm.id ? '编辑业务智能体' : '新建业务智能体'" width="wide">
      <div v-if="agentForm.workflowDefId" class="note" style="margin-top: 0; margin-bottom: 12px">
        该智能体由工作流编排发布（版本 {{ agentForm.workflowVersion || '—' }}）。模型、知识空间、工具与 Skills 将作为编排节点的默认参数；修改节点图请在「AI 工作台」编辑并重新发布。
      </div>
      <div class="form-grid">
        <div class="field"><label>智能体名称 *</label><input v-model="agentForm.name" class="txt" placeholder="如 设备健康诊断助手" /></div>
        <div class="field">
          <label>业务类别</label>
          <select v-model="agentForm.category"><option v-for="c in categories" :key="c" :value="c">{{ c }}</option></select>
        </div>
        <div class="field"><label>图标文字</label><input v-model="agentForm.icon" class="txt" maxlength="2" placeholder="单个汉字或字符" /></div>
        <div class="field">
          <label>主题色</label>
          <select v-model="agentForm.color">
            <option v-for="c in colorOptions" :key="c" :value="c">{{ c }}</option>
          </select>
        </div>
        <div class="field">
          <label>运行状态</label>
          <select v-model="agentForm.status"><option>运行中</option><option>停用</option></select>
        </div>
        <div class="field">
          <label>推理模型</label>
          <select v-model="agentForm.model">
            <option value="">默认（环境变量 LLM_MODEL）</option>
            <option v-for="m in modelOptions" :key="m.id" :value="m.name">{{ m.name }}（{{ m.provider }}）</option>
          </select>
        </div>
        <div class="field">
          <label>知识检索 TopK</label>
          <input v-model.number="agentForm.kbTopK" type="number" min="1" max="20" class="txt" placeholder="5" />
        </div>
        <div class="field">
          <label>绑定知识空间（不选默认全部）</label>
          <select v-model="agentForm.spaceIds" multiple class="multi-select">
            <option v-for="s in spaces" :key="s.id" :value="s.id">{{ s.name }}</option>
          </select>
        </div>
        <div class="field full"><label>能力描述</label><textarea v-model="agentForm.desc" class="txt" rows="2" placeholder="智能体定位与适用场景"></textarea></div>
        <div class="field full"><label>系统提示词 *</label><textarea v-model="agentForm.systemPrompt" class="txt" rows="4" placeholder="定义角色、输出结构与约束"></textarea></div>
        <div class="field full">
          <label>启用工具（不选默认全部已启用工具）</label>
          <div class="check-grid">
            <label v-for="t in enabledTools" :key="t.id" class="check-item">
              <input type="checkbox" :value="t.name" v-model="agentForm.tools" /> {{ t.name }}
            </label>
          </div>
        </div>
        <div class="field full">
          <label>启用 Skills（不选默认全部已启用 Skills）</label>
          <div class="check-grid">
            <label v-for="s in enabledSkills" :key="s.id" class="check-item" :title="s.trigger">
              <input type="checkbox" :value="s.name" v-model="agentForm.skills" /> {{ s.name }}
            </label>
          </div>
        </div>
        <div class="field full">
          <label>接入 MCP 服务（工具自动发现并参与推理）</label>
          <div class="check-grid">
            <label v-for="m in mcps" :key="m.id" class="check-item" :title="m.endpoint">
              <input type="checkbox" :value="m.id" v-model="agentForm.mcpIds" /> {{ m.name }}
              <span class="tag" :class="m.status === 'connected' ? 'green' : 'gray'" style="margin-left: 4px">{{ m.status === 'connected' ? '已连接' : '未连接' }}</span>
            </label>
          </div>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="agentModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitAgent">保存</button>
      </template>
    </Modal>

    <!-- 对话抽屉：Teleport 挂载到 body，左侧会话历史侧栏，右侧消息流（含 Skill 命中与工具调用卡片）与输入区 -->
    <Teleport to="body">
      <div v-if="chatOpen" class="drawer-mask" @click.self="closeChat">
        <div class="drawer-box agent-drawer">
          <div class="drawer-head">
            <div class="row" style="min-width: 0">
              <div class="agent-icon" :style="{ backgroundColor: chatAgent?.color || '#7C5CFC', width: '34px', height: '34px', flexBasis: '34px', fontSize: '14px', borderRadius: '10px' }">{{ chatAgent?.icon || '智' }}</div>
              <div style="min-width: 0">
                <div class="bold ellipsis" style="color: var(--text)">{{ chatAgent?.name }}</div>
                <div class="fs12 muted ellipsis">{{ chatAgent?.category }} · {{ chatAgent?.desc }}</div>
              </div>
            </div>
            <div class="modal-close" @click="closeChat">×</div>
          </div>
          <div class="agent-chat-shell">
            <!-- 会话侧栏：展示历史会话（标题/消息数/更新时间），支持新建、切换、重命名、删除 -->
            <div class="session-pane">
              <div class="row-between" style="margin-bottom: 8px">
                <span class="bold fs13">会话历史</span>
                <button class="btn btn-xs btn-primary" @click="newSession">＋ 新会话</button>
              </div>
              <div class="session-list">
                <div
                  v-for="s in sessions"
                  :key="s.id"
                  class="session-item"
                  :class="{ active: currentSessionId === s.id }"
                  @click="openSession(s)"
                >
                  <div class="session-title ellipsis" :title="s.title">{{ s.title || '新会话' }}</div>
                  <div class="session-meta">{{ s.messageCount || 0 }} 条 · {{ formatTime(s.updatedAt) }}</div>
                  <div class="session-actions" @click.stop>
                    <button class="btn btn-xs" @click="renameSession(s)">重命名</button>
                    <button class="btn btn-xs btn-danger" @click="removeSession(s)">删除</button>
                  </div>
                </div>
                <div v-if="!sessions.length" class="fs12 muted" style="padding: 10px 4px">暂无历史会话，发送问题后自动保存</div>
              </div>
            </div>
            <!-- 对话主区：空态展示智能体简介/可用工具/快捷提问；消息流展示 Skill 命中标签、工具调用卡片与流式内容 -->
            <div class="chat-main">
              <div class="drawer-body" ref="chatBodyEl">
                <template v-if="!chatMessages.length">
                  <div class="empty" style="padding: 30px 10px">
                    与「{{ chatAgent?.name }}」开始对话<br />
                    <template v-if="chatAgent?.agentKind === 'workflow'">
                      编排版本：{{ chatAgent?.workflowVersion || '—' }} · 按编排节点执行本体/知识库/模型/Skill 等能力<br />
                    </template>
                    <template v-else>
                      可用工具：{{ agentToolNames }}<br />
                    </template>
                    系统提示词：{{ chatAgent?.systemPrompt }}
                  </div>
                  <div class="quick-chips" style="justify-content: center">
                    <span v-for="q in quickPrompts" :key="q" class="quick-chip" @click="askQuick(q)">{{ q }}</span>
                  </div>
                </template>
                <div v-for="(m, i) in chatMessages" :key="m.id || i" class="msg" :class="m.role === 'user' ? 'user' : ''">
                  <div class="msg-avatar">{{ m.role === 'user' ? '我' : (chatAgent?.icon || '智') }}</div>
                  <div class="msg-bubble">
                    <template v-if="m.role === 'assistant'">
                      <div v-if="m.skills && m.skills.length" class="skill-hit-row">
                        <span class="fs12 muted">命中 Skill：</span>
                        <span v-for="sk in m.skills" :key="sk.name" class="skill-chip" :title="sk.effect">{{ sk.name }}</span>
                      </div>
                      <!-- 模型思考过程（reasoning 流式字段）：默认折叠，流式生成时展开 -->
                      <details v-if="m.reasoning" class="reasoning-box" :open="m.streaming">
                        <summary>思考过程</summary>
                        <div class="reasoning-text">{{ m.reasoning }}</div>
                      </details>
                      <div v-if="m.toolCalls && m.toolCalls.length" class="tool-call-list">
                        <div v-for="tc in m.toolCalls" :key="tc.id || tc.name" class="tool-call-card" :class="tc.status">
                          <div class="row-between">
                            <span class="bold fs12">{{ tc.displayName || tc.name }}</span>
                            <span class="tag" :class="tc.status === 'completed' ? 'green' : tc.status === 'failed' ? 'red' : 'yellow'">
                              {{ tc.status === 'completed' ? '已完成' : tc.status === 'failed' ? '失败' : '执行中' }}
                            </span>
                          </div>
                          <div class="fs12 muted" style="margin-top: 2px">
                            {{ tc.toolType === 'mcp' ? 'MCP' : '内置工具' }}
                            <template v-if="tc.server"> · {{ tc.server }}</template>
                            <template v-if="tc.elapsedMs"> · {{ tc.elapsedMs }}ms</template>
                          </div>
                          <div v-if="tc.arguments && Object.keys(tc.arguments).length" class="tool-detail">
                            参数：{{ shortJson(tc.arguments) }}
                          </div>
                          <div v-if="tc.error" class="tool-detail" style="color: var(--red)">错误：{{ tc.error }}</div>
                          <div v-else-if="tc.result" class="tool-detail">结果：{{ shortJson(tc.result) }}</div>
                        </div>
                      </div>
                    </template>
                    <template v-if="m.role === 'assistant' && m.error">
                      <span style="color: var(--red)">{{ m.error }}</span>
                    </template>
                    <template v-else>
                      {{ m.content }}<span v-if="m.streaming" class="muted">▍</span>
                    </template>
                  </div>
                </div>
              </div>
              <!-- 底部输入区：Enter 发送、Shift+Enter 换行，流式生成时切换为停止按钮，下方展示会话状态提示 -->
              <div class="drawer-foot">
                <div class="chat-input-row">
                  <textarea v-model="chatInput" :disabled="chatStreaming" placeholder="输入业务问题，Enter 发送，Shift+Enter 换行" @keydown.enter.exact.prevent="sendChat"></textarea>
                  <button v-if="chatStreaming" class="btn btn-danger" @click="stopChat">停止</button>
                  <button v-else class="btn btn-primary" :disabled="!chatInput.trim()" @click="sendChat">发送</button>
                </div>
                <div class="chat-hint">
                  <span>智能体：{{ chatAgent?.name }}</span>
                  <span>{{ currentSessionId ? '继续历史会话' : '新会话（自动保存）' }}</span>
                  <span>工具调用与 Skills 命中会实时展示并入库</span>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'
import { sseRequest } from '../utils/sse'

// 全量加载中标记与表单提交中标记
const loading = ref(false)
const busy = ref(false)
// 业务智能体列表及可绑定的知识空间、工具、Skills、模型、MCP 服务列表
const agents = ref<any[]>([])
const spaces = ref<any[]>([])
const tools = ref<any[]>([])
const skills = ref<any[]>([])
const models = ref<any[]>([])
const mcps = ref<any[]>([])
// 业务类别与主题色可选项
const categories = ['运维', '经营', '优化', '运营', '通用']
const colorOptions = ['#7C5CFC', '#2E7CF6', '#22A06B', '#F2A93B', '#0EA5A5', '#E5484D']

// 列表筛选条件：业务类别与关键字
const categoryFilter = ref('')
const keyword = ref('')

// 仅已启用工具 / 已启用 Skills，用于编辑弹窗中的复选框选项
const enabledTools = computed(() => tools.value.filter((t) => t.on))
const enabledSkills = computed(() => skills.value.filter((s) => s.on))
// 可选推理模型：排除停用模型、向量嵌入模型与名称含 embedding 的模型
const modelOptions = computed(() => models.value.filter((m) => m.on && m.role !== '向量嵌入' && !String(m.name || '').toLowerCase().includes('embedding')))

// 智能体过滤结果：按业务类别精确匹配，并按名称/描述/类别模糊匹配关键字
const filteredAgents = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return agents.value.filter((a) => {
    if (categoryFilter.value && a.category !== categoryFilter.value) return false
    if (!kw) return true
    return [a.name, a.desc, a.category].some((v) => String(v || '').toLowerCase().includes(kw))
  })
})

// KPI 计算属性：运行中数量、累计调用次数、覆盖类别数、调用次数最高的智能体
const runningCount = computed(() => agents.value.filter((a) => a.status === '运行中').length)
const totalCalls = computed(() => agents.value.reduce((sum, a) => sum + Number(a.callCount || 0), 0))
const categoryCount = computed(() => new Set(agents.value.map((a) => a.category)).size)
const topAgent = computed(() => {
  if (!agents.value.length) return null
  return [...agents.value].sort((a, b) => Number(b.callCount || 0) - Number(a.callCount || 0))[0]
})

// 数字千分位格式化（中文区域），非法值回退为 0
function formatNum(v: any) {
  const n = Number(v || 0)
  return Number.isNaN(n) ? '0' : n.toLocaleString('zh-CN')
}

// 将时间字符串截取为 MM-DD HH:mm 形式用于会话列表展示
function formatTime(v: any) {
  if (!v) return ''
  const s = String(v)
  return s.length > 16 ? s.slice(5, 16) : s
}

// 将工具调用参数/结果序列化为字符串并截断至 220 字符，用于工具调用卡片摘要展示
function shortJson(v: any) {
  try {
    const text = typeof v === 'string' ? v : JSON.stringify(v)
    return text.length > 220 ? text.slice(0, 220) + '...' : text
  } catch {
    return String(v)
  }
}

// 并行加载业务智能体列表与知识空间/工具/Skills/模型/MCP 选项；
// 仅智能体列表加载失败时提示错误，其他选项失败静默忽略
async function loadAll() {
  loading.value = true
  try {
    const res = await Promise.allSettled([
      http.get('/api/agent/biz'),
      http.get('/api/kb/spaces'),
      http.get('/api/agent/tools'),
      http.get('/api/agent/skills'),
      (JSON.parse(localStorage.getItem('ontology_user') || '{}')?.roleCode === 'readonly' ? Promise.resolve([]) : http.get('/api/agent/models')),
      (JSON.parse(localStorage.getItem('ontology_user') || '{}')?.roleCode === 'readonly' ? Promise.resolve([]) : http.get('/api/agent/mcps')),
    ])
    if (res[0].status === 'fulfilled') agents.value = res[0].value || []
    if (res[1].status === 'fulfilled') spaces.value = res[1].value || []
    if (res[2].status === 'fulfilled') tools.value = res[2].value || []
    if (res[3].status === 'fulfilled') skills.value = res[3].value || []
    if (res[4].status === 'fulfilled') models.value = res[4].value || []
    if (res[5].status === 'fulfilled') mcps.value = res[5].value || []
    if (res[0].status === 'rejected') ElMessage.error('智能体加载失败')
  } finally {
    loading.value = false
  }
}

// 编辑
// 智能体编辑弹窗状态与表单；workflowDefId/workflowVersion 非空表示由 AI 工作台编排发布的编排型智能体
const agentModal = ref(false)
const agentForm = reactive<any>({
  id: 0,
  workflowDefId: null,
  workflowVersion: '',
  name: '',
  category: '运维',
  icon: '',
  color: '#7C5CFC',
  status: '运行中',
  desc: '',
  systemPrompt: '',
  tools: [],
  skills: [],
  mcpIds: [],
  spaceIds: [],
  model: '',
  kbTopK: 5,
})

// 打开智能体弹窗：传入 a 为编辑（回填绑定配置与编排信息），否则新建并使用默认提示词与主题色
function openAgentModal(a?: any) {
  Object.assign(agentForm, {
    id: a?.id || 0,
    workflowDefId: a?.workflowDefId || null,
    workflowVersion: a?.workflowVersion || '',
    name: a?.name || '',
    category: a?.category || '运维',
    icon: a?.icon || '',
    color: a?.color || colorOptions[agents.value.length % colorOptions.length],
    status: a?.status || '运行中',
    desc: a?.desc || '',
    systemPrompt: a?.systemPrompt || '你是能源运营业务智能体，请结合能源本体与业务数据给出结构化、可执行的建议。',
    tools: [...(a?.tools || [])],
    skills: [...(a?.skills || [])],
    mcpIds: [...(a?.mcpIds || [])],
    spaceIds: [...(a?.spaceIds || [])],
    model: a?.model || '',
    kbTopK: a?.kbTopK || 5,
  })
  agentModal.value = true
}

// 保存智能体：校验名称与系统提示词，有 id 走 PUT /api/agent/biz/{id}，否则 POST /api/agent/biz
async function submitAgent() {
  if (!agentForm.name.trim()) {
    ElMessage.warning('请填写智能体名称')
    return
  }
  if (!agentForm.systemPrompt.trim()) {
    ElMessage.warning('请填写系统提示词')
    return
  }
  busy.value = true
  try {
    const payload = { ...agentForm, name: agentForm.name.trim() }
    if (agentForm.id) await http.put(`/api/agent/biz/${agentForm.id}`, payload)
    else await http.post('/api/agent/biz', payload)
    ElMessage.success('智能体已保存')
    agentModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除业务智能体（二次确认后删除并刷新列表）
async function removeAgent(a: any) {
  try {
    await ElMessageBox.confirm(`确认删除业务智能体「${a.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/agent/biz/${a.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 对话
// 对话抽屉状态：显隐、当前智能体、消息列表、输入框、流式生成标记、消息容器引用、
// 历史会话列表、当前会话 ID，以及用于中断 SSE 的 AbortController
const chatOpen = ref(false)
const chatAgent = ref<any>(null)
const chatMessages = ref<any[]>([])
const chatInput = ref('')
const chatStreaming = ref(false)
const chatBodyEl = ref<HTMLElement | null>(null)
const sessions = ref<any[]>([])
const currentSessionId = ref<number>(0)
let chatAbort: AbortController | null = null

// 根据当前智能体业务类别返回空态快捷提问示例
const quickPrompts = computed(() => {
  const cat = chatAgent.value?.category
  if (cat === '经营') return ['帮我分析本月各站点收益差异', '光伏电站发电量预测的关键影响因素有哪些？', '如何识别结算单中的异常差异？']
  if (cat === '优化') return ['当前分时电价下储能如何削峰填谷？', '给出储能充放电策略与风险提示', '如何评估储能系统健康状态？']
  if (cat === '运营') return ['跨点位资源调度应优先考虑哪些因素？', '给出本周运维资源调度建议', '如何平衡设备检修与供电可靠性？']
  return ['设备告警如何快速定位根因？', '光伏逆变器过温告警如何处置？', '储能柜过温告警的排查步骤是什么？']
})

// 当前智能体可用工具名称展示文本，未显式绑定时显示默认内置工具说明
const agentToolNames = computed(() => {
  const list = chatAgent.value?.tools || []
  return list.length ? list.join('、') : '知识检索、本体查询、工单创建等已启用工具'
})

// 对话消息容器滚动到底部
function scrollChat() {
  nextTick(() => {
    if (chatBodyEl.value) chatBodyEl.value.scrollTop = chatBodyEl.value.scrollHeight
  })
}

// 加载指定业务智能体的历史会话列表（agentType=biz），失败时置空
async function loadSessions(agent: any) {
  if (!agent?.id) return
  try {
    sessions.value = (await http.get('/api/agent/sessions', { agentType: 'biz', agentId: agent.id })) || []
  } catch {
    sessions.value = []
  }
}

// 打开智能体对话抽屉：重置消息与当前会话，并加载该智能体的历史会话列表
function openChat(a: any) {
  chatAgent.value = a
  chatMessages.value = []
  chatInput.value = ''
  currentSessionId.value = 0
  sessions.value = []
  chatOpen.value = true
  loadSessions(a)
}

// 关闭对话抽屉：若仍在流式生成则中止 SSE 请求
function closeChat() {
  if (chatStreaming.value) {
    chatAbort?.abort()
    chatStreaming.value = false
    chatAbort = null
  }
  chatOpen.value = false
}

// 停止生成：中止 SSE 请求，并把最后一条空的流式助手消息标记为「已停止生成」
function stopChat() {
  chatAbort?.abort()
  chatAbort = null
  chatStreaming.value = false
  const last = chatMessages.value[chatMessages.value.length - 1]
  if (last && last.role === 'assistant' && last.streaming) {
    last.streaming = false
    if (!last.content && !last.error) last.content = '（已停止生成）'
  }
}

// 点击快捷提问：填入输入框并直接发送（流式生成中禁止）
function askQuick(q: string) {
  if (chatStreaming.value) return
  chatInput.value = q
  sendChat()
}

// 新建会话：流式生成中禁止操作；清空当前会话 ID、消息与输入框
function newSession() {
  if (chatStreaming.value) return
  currentSessionId.value = 0
  chatMessages.value = []
  chatInput.value = ''
}

// 切换历史会话：加载该会话的消息记录（含工具调用与命中 Skills）并回填到消息列表
async function openSession(s: any) {
  if (chatStreaming.value) return
  try {
    const res = await http.get(`/api/agent/sessions/${s.id}/messages`)
    currentSessionId.value = s.id
    chatMessages.value = (res?.messages || []).map((m: any) => ({
      id: m.id,
      role: m.role,
      content: m.content || '',
      reasoning: m.reasoning || '',
      toolCalls: m.toolCalls || [],
      skills: m.skills || [],
      error: m.error || '',
      streaming: false,
    }))
    scrollChat()
  } catch (e: any) {
    ElMessage.error(e?.message || '会话加载失败')
  }
}

// 重命名会话：弹窗输入新标题后 PUT /api/agent/sessions/{id}，成功后刷新会话列表
async function renameSession(s: any) {
  try {
    const res: any = await ElMessageBox.prompt('请输入新的会话标题', '重命名会话', {
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValue: s.title || '',
      inputPlaceholder: '会话标题',
    })
    const title = String(res?.value || '').trim()
    if (!title) {
      ElMessage.warning('标题不能为空')
      return
    }
    await http.put(`/api/agent/sessions/${s.id}`, { title })
    ElMessage.success('已重命名')
    if (chatAgent.value) await loadSessions(chatAgent.value)
  } catch {
    // cancelled
  }
}

// 删除会话：确认后调用删除接口；若删除的是当前会话则清空消息区，并刷新会话列表
async function removeSession(s: any) {
  try {
    await ElMessageBox.confirm(`确认删除会话「${s.title || '新会话'}」及其消息记录？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/agent/sessions/${s.id}`)
    if (currentSessionId.value === s.id) {
      currentSessionId.value = 0
      chatMessages.value = []
    }
    ElMessage.success('会话已删除')
    if (chatAgent.value) await loadSessions(chatAgent.value)
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 合并工具调用状态到助手消息：按 id/name 查找已有调用项并更新（状态/参数/结果/耗时），否则追加新项
function mergeToolCall(msg: any, data: any) {
  const list = Array.isArray(msg.toolCalls) ? [...msg.toolCalls] : []
  const id = data?.id || data?.name || 'tool'
  const idx = list.findIndex((x: any) => (x.id || x.name) === id)
  const item = {
    id,
    name: data?.name || '',
    displayName: data?.displayName || data?.name || '',
    toolType: data?.toolType || 'builtin',
    server: data?.server || '',
    status: data?.status || 'running',
    arguments: data?.arguments,
    result: data?.result,
    elapsedMs: data?.elapsed_ms ?? data?.elapsedMs ?? 0,
    error: data?.error || '',
  }
  if (idx >= 0) list[idx] = { ...list[idx], ...item }
  else list.push(item)
  msg.toolCalls = list
}

// 合并命中的 Skills 到助手消息：按 name 去重追加
function mergeSkills(msg: any, list: any[]) {
  if (!Array.isArray(list) || !list.length) return
  const existing = Array.isArray(msg.skills) ? [...msg.skills] : []
  for (const sk of list) {
    if (!existing.some((x: any) => x.name === sk.name)) existing.push(sk)
  }
  msg.skills = existing
}

// 发送对话消息：构造最近 6 条历史消息作为上下文，通过 SSE 调用 /api/agent/biz/{id}/chat；
// 依次处理 start（获取会话 ID）/ delta（增量拼接内容）/ skill（命中 Skills）/ tool（工具调用）/ end（最终内容与工具结果）/ error 事件
async function sendChat() {
  const question = chatInput.value.trim()
  if (!question || chatStreaming.value || !chatAgent.value) return
  chatInput.value = ''
  const history = chatMessages.value
    .filter((m) => m.content && !m.streaming && !m.error)
    .slice(-6)
    .map((m) => ({ role: m.role, content: m.content }))
  chatMessages.value.push({ role: 'user', content: question })
  chatMessages.value.push({ role: 'assistant', content: '', reasoning: '', streaming: true, error: '', toolCalls: [], skills: [] })
  const idx = chatMessages.value.length - 1
  scrollChat()
  chatStreaming.value = true
  chatAbort = new AbortController()
  try {
    const payload: any = { question, history }
    if (currentSessionId.value) payload.sessionId = currentSessionId.value
    await sseRequest(
      `/api/agent/biz/${chatAgent.value.id}/chat`,
      payload,
      (event, data) => {
        const msg = chatMessages.value[idx]
        if (!msg) return
        if (event === 'start') {
          if (data?.sessionId) currentSessionId.value = Number(data.sessionId)
        } else if (event === 'delta') {
          msg.content += data?.content || ''
          scrollChat()
        } else if (event === 'reasoning') {
          // 模型思考过程增量：累积到消息上，由折叠面板展示
          msg.reasoning = (msg.reasoning || '') + (data?.content || '')
          scrollChat()
        } else if (event === 'skill') {
          mergeSkills(msg, data?.skills || [])
        } else if (event === 'tool') {
          mergeToolCall(msg, data)
          scrollChat()
        } else if (event === 'end') {
          if (data?.content) msg.content = data.content
          if (data?.reasoning) msg.reasoning = data.reasoning
          if (Array.isArray(data?.toolCalls)) {
            for (const tc of data.toolCalls) {
              mergeToolCall(msg, {
                id: tc.id,
                name: tc.name,
                displayName: tc.displayName,
                toolType: tc.toolType,
                server: tc.server,
                status: tc.status,
                arguments: tc.arguments,
                result: tc.result,
                elapsed_ms: tc.elapsedMs,
                error: tc.error,
              })
            }
          }
          if (Array.isArray(data?.skills)) mergeSkills(msg, data.skills)
          msg.streaming = false
          scrollChat()
        } else if (event === 'error') {
          if (data?.sessionId) currentSessionId.value = Number(data.sessionId)
          msg.streaming = false
          msg.error = data?.message || '智能体调用失败'
          scrollChat()
        }
      },
      chatAbort.signal,
    )
  } catch (e: any) {
    const msg = chatMessages.value[idx]
    if (msg && msg.streaming) {
      msg.streaming = false
      msg.error = e?.message || '智能体调用失败'
    }
  } finally {
    const msg = chatMessages.value[idx]
    if (msg && msg.streaming) msg.streaming = false
    chatStreaming.value = false
    chatAbort = null
    if (chatAgent.value) await loadSessions(chatAgent.value)
    loadAll()
  }
}

// 页面初始化：加载全部数据；若路由 query 携带 agentId（如从 AI 工作台跳转），自动打开对应智能体对话
const route = useRoute()
onMounted(async () => {
  await loadAll()
  const openId = Number(route.query.agentId || 0)
  if (openId) {
    const target = agents.value.find((a: any) => Number(a.id) === openId)
    if (target) openChat(target)
  }
})
</script>

<style scoped>
.agent-drawer {
  width: 920px;
  max-width: 96vw;
}
/* 思考过程折叠面板：浅色中性背景，流式生成时默认展开 */
.reasoning-box {
  margin-bottom: 8px;
  border: 1px solid var(--line, var(--border));
  border-radius: 6px;
  background: var(--surface-muted, #f7f7fb);
  padding: 6px 10px;
  font-size: 12px;
}
.reasoning-box summary {
  cursor: pointer;
  color: var(--muted, #6b7280);
  user-select: none;
  outline: none;
}
.reasoning-text {
  margin-top: 6px;
  white-space: pre-wrap;
  line-height: 1.7;
  color: var(--muted, #6b7280);
  max-height: 240px;
  overflow: auto;
}
.agent-chat-shell {
  flex: 1;
  min-height: 0;
  display: flex;
}
.session-pane {
  width: 200px;
  flex: 0 0 200px;
  border-right: 1px solid var(--line);
  padding: 12px 10px;
  overflow-y: auto;
  background: #fcfbff;
}
.session-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.session-item {
  border: 1px solid var(--line);
  border-radius: 9px;
  padding: 8px 9px;
  cursor: pointer;
  background: #fff;
  transition: all 0.15s;
}
.session-item:hover {
  border-color: var(--primary);
}
.session-item.active {
  border-color: var(--primary);
  background: #f6f3ff;
}
.session-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text);
}
.session-meta {
  font-size: 11px;
  color: var(--text-3);
  margin: 3px 0 5px;
}
.session-actions {
  display: flex;
  gap: 4px;
}
.chat-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}
.tool-call-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 8px;
}
.tool-call-card {
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 7px 9px;
  background: #faf9ff;
}
.tool-call-card.failed {
  border-color: #f3c1c3;
  background: #fff7f7;
}
.tool-detail {
  font-size: 11.5px;
  color: var(--text-2);
  margin-top: 4px;
  word-break: break-all;
  white-space: pre-wrap;
}
.skill-hit-row {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 6px;
}
.skill-chip {
  font-size: 11px;
  padding: 2px 8px;
  border-radius: 10px;
  background: #efe9ff;
  color: var(--primary);
  cursor: help;
}
.multi-select {
  min-height: 72px;
  height: auto;
}
.check-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 14px;
  padding: 6px 0;
}
.check-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12.5px;
  color: var(--text-2);
  cursor: pointer;
}
</style>
