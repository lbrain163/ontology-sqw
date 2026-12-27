<template>
  <div class="page agents">
    <!-- 页面头部：标题说明 + 刷新 / 新建智能体按钮 -->
    <div class="page-head">
      <div>
        <div class="page-title">业务智能体</div>
        <div v-if="managedModel" class="page-desc">智能体负责对话与会话历史。可直接使用 {{ managedModel }}，或引用 AI 工作台发布的工作流。对话不会调用自定义 MCP 服务或创建工单。</div>
        <div v-else class="page-desc">面向能源运营场景沉淀业务智能体：设备健康诊断、光伏发电预测、储能运行策略、智能调度、结算稽核与知识问答，支持工具调用、Skills 注入、MCP 工具接入与会话持久化。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadModel(); loadAll()">{{ loading ? '刷新中...' : '刷新' }}</button>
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
        <div class="kpi-value ellipsis" :title="topAgent?.name" style="font-size: 17px; padding-top: 7px">{{ topAgent?.name || '—' }}</div>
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
      <input v-model="keyword" class="txt w220" placeholder="搜索智能体 / 工作流" />
      <span style="flex: 1"></span>
      <span class="chip">共 {{ filteredAgents.length }} 个智能体</span>
    </div>

    <!-- 智能体卡片列表：展示图标/名称/类别/状态/工具数/Skills 数/调用次数/提示词/绑定信息，
         编排型智能体（agentKind=workflow）额外展示编排版本标签；支持开始对话（仅运行中可用）、编辑、删除 -->
    <div class="grid g3 agent-list">
      <div v-for="a in filteredAgents" :key="a.id" class="agent-card">
        <div class="row agent-heading">
          <div class="agent-icon" :style="{ backgroundColor: a.color || '#7C5CFC' }">{{ a.icon || a.name?.slice(0, 1) }}</div>
          <div class="grow bold ellipsis" :title="a.name">{{ a.name }}</div>
          <div class="agent-calls">
            <div class="fs12 muted">累计调用</div>
            <div class="bold num" style="color: var(--primary); font-size: 16px">{{ formatNum(a.callCount) }}</div>
          </div>
        </div>
        <div class="row wrap agent-tags">
          <span class="tag" :title="a.category">{{ a.category }}</span>
          <span v-if="a.agentKind === 'workflow'" class="tag cyan">工作流 {{ a.workflowVersion }}</span>
          <span class="tag" :class="a.status === '运行中' ? 'green' : 'gray'">{{ a.status }}</span>
          <span v-if="managedModel" class="tag blue" :title="managedModel">{{ managedModel }}</span>
          <span v-else class="tag blue">{{ (a.tools || []).length || '默认' }} 工具</span>
          <span v-if="!a.workflowDefId" class="tag cyan">{{ (a.skills || []).length || '全部' }} Skills</span>
        </div>
        <div class="agent-desc">{{ a.desc || '暂无描述' }}</div>
        <div class="fs12 muted ellipsis" :title="a.systemPrompt">提示词：{{ a.systemPrompt || '—' }}</div>
        <router-link v-if="a.workflowDefId" class="workflow-link" :to="{ path: '/workbench', query: { defId: a.workflowDefId } }">
          <span class="ellipsis">{{ a.workflowName || '工作流 #' + a.workflowDefId }}</span>
          <span>编辑工作流 ↗</span>
        </router-link>
        <div v-else class="fs12 muted ellipsis">
          绑定：{{ (a.spaceIds || []).length ? `${a.spaceIds.length} 个知识空间` : '全部知识空间' }} · <template v-if="managedModel">仅检索已审核资料</template><template v-else>{{ a.model || '默认模型' }} · {{ (a.mcpIds || []).length }} 个 MCP</template>
        </div>
        <div class="row-between wrap agent-actions">
          <button class="btn btn-sm btn-primary" :disabled="a.status !== '运行中'" @click="openChat(a)">开始对话</button>
          <div class="row wrap">
            <button class="btn btn-sm" @click="openAccess(a)">对外接入</button>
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
      <div class="form-grid">
        <div class="field"><label>智能体名称 *</label><input v-model="agentForm.name" class="txt" placeholder="如 设备健康诊断助手" /></div>
        <div class="field">
          <label>业务类别</label>
          <select v-model="agentForm.category"><option v-for="c in categories" :key="c" :value="c">{{ c }}</option></select>
        </div>
        <div class="field full workflow-field">
          <div class="row-between">
            <label for="workflow-version">引用工作流（可选）</label>
            <button v-if="agentForm.workflowDefId" type="button" class="unbind" @click="changeWorkflow(null)">解除引用</button>
          </div>
          <el-select id="workflow-version" :model-value="agentForm.workflowVersionId" filterable clearable
                     aria-label="引用工作流" placeholder="不引用，使用智能体自身配置" :loading="workflowLoading"
                     no-data-text="尚无已发布工作流" no-match-text="未找到匹配的工作流"
                     @change="changeWorkflow">
            <el-option v-if="agentForm.workflowVersionId && !hasCurrentVersion" :value="agentForm.workflowVersionId"
                       :label="agentForm.workflowName + ' · ' + agentForm.workflowVersion" disabled />
            <el-option v-for="w in workflowOptions" :key="w.versionId" :value="w.versionId"
                       :label="w.name + ' · ' + w.version + '  (#' + w.defId + ')'" />
          </el-select>
          <div v-if="workflowError" class="binding-error">工作流列表加载失败。<button type="button" class="unbind" @click="loadWorkflowOptions">重试</button></div>
          <div v-else-if="agentForm.workflowDefId && !workflowLoading && !hasCurrentVersion" class="binding-error">原版本不可用，请重新选择或解除引用。</div>
          <div v-else-if="agentForm.workflowDefId" class="hint">对话按选定版本运行。工作台草稿不会影响已发布的对话，解除引用后保留会话记录。</div>
          <div v-else class="hint">选择 AI 工作台发布的版本后，工作流将处理每次提问，智能体保存对话历史。</div>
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
          <input v-if="managedModel" class="txt" :value="managedModel + '（服务端托管）'" readonly />
          <select v-else v-model="agentForm.model">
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
        <div v-if="!managedModel" class="field full">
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
        <div v-if="!managedModel" class="field full">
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

    <!-- 对外接入弹窗：为当前智能体签发 / 管理 API Key，并展示外部系统 SSE 调用示例 -->
    <OpenAccessModal v-model="accessModal" target-type="agent" :target-id="accessAgent?.id || 0" :target-name="accessAgent?.name || ''" />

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
                    <button class="btn btn-xs btn-danger" :disabled="chatStreaming" @click="removeSession(s)">删除</button>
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
                      使用工作流「{{ chatAgent.workflowName }}」{{ chatAgent.workflowVersion }}<br />
                      <template v-if="backupAssistant">可以按项目、站点或设备提问，再沿用上次结果继续追问。<br /></template>
                    </template>
                    <template v-else-if="managedModel">可检索已审核的知识片段，回答将自动保存到当前会话。<br /></template>
                    <template v-else>
                      可用工具：{{ agentToolNames }}<br />
                    </template>
                    <template v-if="!chatAgent?.workflowDefId">系统提示词：{{ chatAgent?.systemPrompt }}</template>
                  </div>
                  <div class="quick-chips" style="justify-content: center">
                    <span v-for="q in quickPrompts" :key="q" class="quick-chip" @click="askQuick(q)">{{ q }}</span>
                  </div>
                </template>
                <div v-for="(m, i) in chatMessages" :key="m.id || i" class="msg" :class="m.role === 'user' ? 'user' : ''">
                  <div class="msg-avatar">{{ m.role === 'user' ? '我' : (chatAgent?.icon || '智') }}</div>
                  <AgentBubble :message="m" />
                </div>
              </div>
              <!-- 底部输入区：Enter 发送、Shift+Enter 换行，流式生成时切换为停止按钮，下方展示会话状态提示 -->
              <div class="drawer-foot">
                <ManagedNotice :model="managedModel" :scene="chatAgent?.agentKind === 'workflow' ? 'workflow' : undefined" />
                <div class="chat-input-row">
                  <textarea v-model="chatInput" :disabled="chatStreaming" placeholder="输入业务问题，Enter 发送，Shift+Enter 换行" @keydown.enter.exact.prevent="sendChat"></textarea>
                  <button v-if="chatStreaming" class="btn btn-danger" @click="stopChat">停止</button>
                  <button v-else class="btn btn-primary" :disabled="!chatInput.trim() || managedModel === null" @click="sendChat">发送</button>
                </div>
                <div class="chat-hint">
                  <span>智能体：{{ chatAgent?.name }}</span>
                  <span v-if="chatAgent?.workflowDefId">工作流 {{ chatAgent.workflowVersion }}</span>
                  <span>{{ currentSessionId ? '继续历史会话' : '新会话（自动保存）' }}</span>
                  <span v-if="!managedModel">工具调用与 Skills 命中会实时展示并入库</span>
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
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from '../components/Modal.vue'
import OpenAccessModal from '../components/OpenAccessModal.vue'
import { http } from '../utils/http'
import AgentBubble from '../components/AgentBubble.vue'
import ManagedNotice from '../components/ManagedNotice.vue'
import { useManagedModel } from '../utils/managedModel'
import { useAgentChat } from '../utils/agentChat'

const { managedModel, loadModel } = useManagedModel()

// 对外接入弹窗状态：accessAgent 为当前签发 API Key 的智能体
const accessModal = ref(false)
const accessAgent = ref<any>(null)
// 打开对外接入弹窗：记录目标智能体后显示弹窗，弹窗内自行加载密钥列表
function openAccess(a: any) {
  accessAgent.value = a
  accessModal.value = true
}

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
const categories = ['运维', '经营', '优化', '运营', '通用', '编排应用']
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
    return [a.name, a.desc, a.category, a.workflowName].some((v) => String(v || '').toLowerCase().includes(kw))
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
  const s = String(v).replace('T', ' ')
  return s.length > 16 ? s.slice(5, 16) : s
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
  workflowVersionId: null,
  workflowName: '',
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

type PublishedWorkflow = { defId: number; versionId: number; name: string; version: string }
const workflowOptions = ref<PublishedWorkflow[]>([])
const workflowLoading = ref(false)
const workflowError = ref(false)
const hasCurrentVersion = computed(() => workflowOptions.value.some(w =>
  w.defId === agentForm.workflowDefId && w.versionId === agentForm.workflowVersionId))
let workflowChanged = false

async function loadWorkflowOptions() {
  if (workflowLoading.value) return
  workflowLoading.value = true
  workflowError.value = false
  workflowOptions.value = []
  try {
    workflowOptions.value = await http.get<PublishedWorkflow[]>('/api/workflow/published')
  } catch {
    workflowError.value = true
  } finally {
    workflowLoading.value = false
  }
}

function changeWorkflow(versionId?: number | null) {
  const selected = workflowOptions.value.find(w => w.versionId === versionId)
  if (versionId && !selected) return
  workflowChanged = true
  agentForm.workflowDefId = selected?.defId ?? null
  agentForm.workflowVersionId = selected?.versionId ?? null
  agentForm.workflowName = selected?.name || ''
  agentForm.workflowVersion = selected?.version || ''
}

// 打开智能体弹窗：传入 a 为编辑（回填绑定配置与编排信息），否则新建并使用默认提示词与主题色
function openAgentModal(a?: any) {
  workflowChanged = false
  loadWorkflowOptions()
  Object.assign(agentForm, {
    id: a?.id || 0,
    workflowDefId: a?.workflowDefId || null,
    workflowVersionId: a?.workflowVersionId || null,
    workflowName: a?.workflowName || '',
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
    // 只改普通字段时不提交打开表单时的旧版本，避免覆盖其他人刚发布的新版本。
    const { workflowDefId, workflowVersionId, workflowName, workflowVersion, ...fields } = agentForm
    const payload = { ...fields, name: agentForm.name.trim(),
      ...(workflowChanged ? { workflowDefId, workflowVersionId } : {}) }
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
const {
  chatOpen, agent: chatAgent, chatMessages, chatInput, chatStreaming, chatBodyEl, sessions, currentSessionId,
  loadSessions, openChat, closeChat, stopChat, newSession, openSession, sendChat,
} = useAgentChat('biz', managedModel, loadAll)

// 根据当前智能体业务类别返回空态快捷提问示例
const backupAssistant = computed(() => chatAgent.value?.workflowDefId
  && /备电/.test(chatAgent.value?.workflowName + chatAgent.value?.name))
const quickPrompts = computed(() => {
  if (backupAssistant.value) return ['智慧能源一期有哪些站点？', '南京江宁备电点有哪些设备？', 'BP-01 属于哪个站点和项目？']
  if (chatAgent.value?.workflowDefId) return []
  const cat = chatAgent.value?.category
  if (managedModel.value) {
    if (cat === '经营') return ['PV-0088 发生了什么告警？', '计算光伏发电收益需要哪些数据？', 'P0088 的电价方案有什么问题？']
    if (cat === '优化') return ['ESS-02 告警关联哪张工单？', 'P0088 有哪些储能设备？']
    return ['ESS-02 的告警对应哪张工单？', '站点巡检记录要填什么？', 'DG003 发生了什么告警？']
  }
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

// 点击快捷提问：填入输入框并直接发送（流式生成中禁止）
function askQuick(q: string) {
  if (chatStreaming.value) return
  chatInput.value = q
  sendChat()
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

// 页面初始化：加载全部数据；若路由 query 携带 agentId（如从 AI 工作台跳转），自动打开对应智能体对话
const route = useRoute()
onMounted(async () => {
  await loadAll()
  const openId = Number(route.query.agentId || 0)
  if (openId) {
    const target = agents.value.find((a: any) => Number(a.id) === openId)
    if (target?.status === '运行中') openChat(target)
    else ElMessage.warning(target ? '该智能体已停用，请启用后开始对话' : '未找到该智能体')
  }
})
</script>

<style scoped>
.agents {
  container-type: inline-size;
}
@container (max-width: 990px) {
  .agent-list {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@container (max-width: 655px) {
  .agent-list {
    grid-template-columns: minmax(0, 1fr);
  }
}
.agent-card {
  min-width: 0;
}
.agent-heading {
  gap: 10px;
}
.agent-calls {
  flex: none;
  white-space: nowrap;
  text-align: right;
}
.agent-tags {
  gap: 5px;
}
.agent-tags .tag {
  display: block;
  line-height: 20px;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
}
.agent-desc {
  overflow-wrap: anywhere;
}
.agent-actions {
  margin-top: auto;
}
.workflow-link {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  color: var(--primary);
  text-decoration: none;
  font-size: 12px;
}
.workflow-link span:last-child {
  flex: none;
}
.workflow-link:hover span:last-child,
.unbind:hover {
  text-decoration: underline;
}
.workflow-field {
  padding: 12px;
  border-radius: 9px;
  background: #f7f6ff;
  border: 1px solid var(--line);
}
.workflow-field .hint {
  color: var(--text-2);
  line-height: 1.6;
}
.unbind {
  background: transparent;
  border: 0;
  padding: 0;
  color: var(--primary);
  cursor: pointer;
  font-size: 12px;
}
.binding-error {
  color: var(--red);
}

.agent-drawer {
  width: 920px;
  max-width: 96vw;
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
