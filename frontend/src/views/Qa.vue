<template>
  <!-- 智能问答页：左侧会话列表 + 右侧流式对话区（RAG 检索增强问答） -->
  <div class="page">
    <!-- 页头：标题说明、刷新按钮（loadAll）与新建会话按钮（newSession） -->
    <div class="page-head">
      <div>
        <div class="page-title">智能问答</div>
        <div class="page-desc">基于知识库向量检索增强生成（RAG），回答附带知识片段来源与相似度，可对回答进行有用 / 待改进反馈，所有问答记录自动归档至会话。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
        <button class="btn btn-sm btn-primary" :disabled="streaming" @click="newSession">＋ 新建会话</button>
      </div>
    </div>

    <!-- 问答 KPI 区：累计问答、回答满意度、问答会话数、知识空间数 -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">累计问答</div>
        <div class="kpi-value num">{{ stats.total ?? '—' }}<small>次</small></div>
        <div class="kpi-foot">含演示基线数据</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">回答满意度</div>
        <div class="kpi-value num" style="color: var(--green)">{{ stats.satisfaction ?? '—' }}<small>%</small></div>
        <div class="kpi-foot">好评 {{ stats.up ?? 0 }} · 待改进 {{ stats.down ?? 0 }}</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">问答会话</div>
        <div class="kpi-value num">{{ stats.sessions ?? '—' }}<small>个</small></div>
        <div class="kpi-foot">支持多轮上下文（最近 6 条）</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">知识空间</div>
        <div class="kpi-value num">{{ spaces.length }}<small>个</small></div>
        <div class="kpi-foot">可限定检索范围与 TopK</div>
      </div>
    </div>

    <!-- 问答主布局：左侧会话列表 + 右侧聊天面板 -->
    <div class="qa-layout">
      <!-- 左侧：历史会话列表，点击切换当前会话并加载其历史消息 -->
      <div class="card qa-sessions">
        <div class="card-title">
          <span>会话列表</span>
          <span class="sub">{{ sessions.length }} 条</span>
        </div>
        <div v-if="sessions.length" class="session-list">
          <div
            v-for="s in sessions"
            :key="s.id"
            class="session-item"
            :class="{ active: activeSession && activeSession.id === s.id }"
            @click="selectSession(s)"
          >
            <div class="row-between" style="gap: 6px">
              <div class="session-title ellipsis">{{ s.title || '新会话' }}</div>
              <!-- 删除会话：阻止冒泡，避免触发选中切换（P2-06 / T31） -->
              <span class="fs12 muted" title="删除会话" style="cursor: pointer; flex-shrink: 0" @click.stop="removeSession(s)">删</span>
            </div>
            <div class="fs12 muted mt8">{{ s.updated_at || s.created_at || '' }}</div>
          </div>
        </div>
        <div v-else class="empty">暂无会话<br />在右侧输入问题即可开始</div>
      </div>

      <!-- 右侧：对话面板（会话标题、知识范围与 TopK 配置、消息流、输入框） -->
      <div class="card qa-chat">
        <!-- 对话头部：当前会话标题、生成状态标识、知识空间与 TopK 选择（流式生成期间禁用） -->
        <div class="qa-chat-head">
          <div class="row" style="min-width: 0">
            <span class="bold ellipsis" style="color: var(--text)">{{ activeSession ? activeSession.title || '新会话' : '新会话' }}</span>
            <span v-if="streaming" class="tag blue">生成中...</span>
          </div>
          <div class="row wrap">
            <label class="fs12 muted">知识范围</label>
            <select v-model="spaceId" class="input-sm" style="width: 170px" :disabled="streaming">
              <option value="">全部知识空间</option>
              <option v-for="s in spaces" :key="s.id" :value="String(s.id)">{{ s.name }}</option>
            </select>
            <label class="fs12 muted">TopK</label>
            <input v-model="topK" class="txt input-sm" style="width: 56px" :disabled="streaming" />
          </div>
        </div>

        <!-- 消息滚动区：无消息时展示欢迎语与快捷问题，否则渲染消息气泡、工具状态、参考来源与反馈按钮 -->
        <div ref="messagesEl" class="chat-messages qa-messages">
          <!-- 空状态：欢迎引导 + 快捷提问芯片（点击即发送） -->
          <template v-if="!messages.length">
            <div class="qa-welcome">
              <div class="agent-icon" style="background: linear-gradient(135deg, #8b5cf6, #7c3aed); width: 46px; height: 46px; font-size: 18px">问</div>
              <div class="bold" style="font-size: 16px; color: var(--text); margin-top: 12px">能源运营知识问答助手</div>
              <div class="fs13 muted" style="margin-top: 6px; line-height: 1.8; max-width: 520px">
                基于知识库检索增强回答，引用知识片段并标注来源。支持多轮追问，回答内容会持久化到当前会话。
              </div>
              <div v-if="statsReady" class="quick-chips" style="justify-content: center; margin-top: 16px">
                <span v-for="q in quickQuestions" :key="q" class="quick-chip" @click="askQuick(q)">{{ q }}</span>
              </div>
            </div>
          </template>

          <!-- 消息列表：区分用户消息与助手消息，助手消息包含工具状态、引用来源与满意度反馈 -->
          <template v-else>
            <div v-for="(m, idx) in messages" :key="m.id || idx" class="msg" :class="m.role === 'user' ? 'user' : ''">
              <div class="msg-avatar">{{ m.role === 'user' ? '我' : 'AI' }}</div>
              <div style="max-width: 84%; min-width: 0">
                <div class="msg-bubble" :style="m.role === 'assistant' ? { maxWidth: '100%' } : {}">
                  <div v-if="m.role === 'assistant' && m.toolStatus" class="tool-status" :class="m.toolStatus.state">
                    <i class="status-dot" :class="m.toolStatus.state === 'running' ? 'warn' : m.toolStatus.state === 'failed' ? 'danger' : ''"></i>
                    {{ m.toolStatus.text }}
                  </div>
                  <!-- 模型思考过程（reasoning 流式字段）：默认折叠，流式生成时展开 -->
                  <details v-if="m.role === 'assistant' && m.reasoning" class="reasoning-box" :open="m.streaming">
                    <summary>思考过程</summary>
                    <div class="reasoning-text">{{ m.reasoning }}</div>
                  </details>
                  <span v-if="m.content && m.role === 'user'">{{ m.content }}</span>
                  <span v-else-if="m.content">
                    <component v-for="(part, i) in answerParts(m.content)" :key="i"
                               :is="i % 2 ? 'strong' : 'span'">{{ part }}</component>
                  </span>
                  <span v-else-if="m.streaming" class="muted">正在思考<span class="typing-dots">...</span></span>
                  <span v-else-if="m.error" style="color: var(--red)">{{ m.error }}</span>
                  <span v-if="m.streaming && m.content" class="cursor-blink">▍</span>
                </div>

                <div v-if="m.role === 'assistant' && m.error && m.content" class="msg-meta" style="color: var(--red)">{{ m.error }}</div>

                <div v-if="m.role === 'assistant' && m.citations && m.citations.length" class="citation-list" style="max-width: 100%">
                  <div class="mini-title" style="margin-bottom: 2px">参考来源（{{ m.citations.length }}）</div>
                  <details v-for="(c, ci) in m.citations" :key="ci" class="citation-item" :open="m.citations.length === 1">
                    <summary>
                      <b>[{{ ci + 1 }}] {{ c.docName || '文档 #' + (c.doc_id || c.docId || '') }}</b>
                      <span v-if="c.score !== undefined" class="citation-score">相似度 {{ Number(c.score).toFixed(4) }}</span>
                    </summary>
                    <div class="citation-text">{{ c.snippet || c.content || '' }}</div>
                    <div class="row mt8" style="gap: 10px">
                      <span class="tag gray">{{ c.category || '知识片段' }}</span>
                      <span v-if="c.version" class="muted">版本 {{ c.version }}</span>
                    </div>
                  </details>
                </div>

                <div v-if="m.role === 'assistant'" class="msg-meta">
                  <span v-if="m.model">{{ m.model }}</span>
                  <span v-if="m.createdAt">{{ m.createdAt }}</span>
                  <template v-if="m.id && !m.streaming">
                    <span class="muted">|</span>
                    <button class="fb-btn" :class="{ active: m.feedback === 'up' }" :disabled="!!m.feedback" @click="sendFeedback(m, 'up')">👍 有用</button>
                    <button class="fb-btn" :class="{ active: m.feedback === 'down' }" :disabled="!!m.feedback" @click="sendFeedback(m, 'down')">👎 待改进</button>
                    <span v-if="m.feedback" class="muted">已反馈</span>
                  </template>
                </div>
              </div>
            </div>
          </template>
        </div>

        <!-- 底部输入区：文本域（Enter 发送 / Shift+Enter 换行）+ 发送或停止生成按钮 + 当前检索配置提示 -->
        <div class="chat-input-box">
          <div v-if="stats.managedQa" class="managed-notice">
            仅可提交公开示例。硅基流动将处理检索问题，MiniMax 的 {{ stats.managedModel || 'DeepSeek-Flash' }} 将处理问题、当前会话的相关历史及命中片段。
          </div>
          <div class="chat-input-row">
            <textarea
              v-model="input"
              :disabled="streaming"
              placeholder="请输入能源运营相关问题，Enter 发送，Shift+Enter 换行"
              @keydown.enter.exact.prevent="send"
            ></textarea>
            <button v-if="streaming" class="btn btn-danger" @click="stopStreaming">停止生成</button>
            <button v-else class="btn btn-primary" :disabled="!input.trim()" @click="send">发送</button>
          </div>
          <div class="chat-hint">
            <span>检索范围：{{ spaceLabel }}</span>
            <span>TopK：{{ topK }}</span>
            <span v-if="activeSession">会话 #{{ activeSession.id }}</span>
            <span>回答由大模型基于知识片段生成，请结合原文核实</span>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../utils/http'
import { sseRequest } from '../utils/sse'

/** 页面数据加载中标记 */
const loading = ref(false)
/** 是否正在流式生成回答（生成期间禁用输入、切换会话与配置修改） */
const streaming = ref(false)
/** 会话列表（GET /api/qa/sessions） */
const sessions = ref<any[]>([])
/** 当前选中的会话对象 */
const activeSession = ref<any>(null)
/** 当前会话展示的消息列表（含用户消息与助手消息，助手消息带流式状态字段） */
const messages = ref<any[]>([])
/** 可选知识空间列表（GET /api/kb/spaces） */
const spaces = ref<any[]>([])
/** 问答统计数据（GET /api/qa/stats 返回：total、satisfaction、up、down、sessions） */
const stats = ref<any>({})
const statsReady = ref(false)
/** 选中的知识空间 ID（空字符串表示全部知识空间） */
const spaceId = ref('')
/** 检索 TopK 配置（字符串形式，发送时转为数字，默认 5） */
const topK = ref('5')
/** 输入框内容 */
const input = ref('')
/** 消息滚动容器 DOM 引用，用于自动滚动到底部 */
const messagesEl = ref<HTMLElement | null>(null)
/** 当前 SSE 请求的 AbortController，用于「停止生成」时中断流 */
let controller: AbortController | null = null

/** 快捷示例问题列表 */
const quickQuestions = computed(() => stats.value.managedQa ? [
  'ESS-02 的告警对应哪张工单？',
  'PV-0088 发生了什么告警？',
  'P0088 的电价是多少？',
  '设备台账有哪些必填信息？',
] : [
  '储能电站电池簇告警如何处置？',
  '光伏站点并网验收需要哪些资料？',
  '油机发电机组日常巡检周期与要点？',
  '能源站点设备台账应包含哪些属性？',
])

/** 当前检索范围展示文案：未选空间显示「全部知识空间」，否则显示对应空间名称 */
const spaceLabel = computed(() => {
  if (!spaceId.value) return '全部知识空间'
  const s = spaces.value.find((x) => String(x.id) === String(spaceId.value))
  return s ? s.name : '全部知识空间'
})

/**
 * 将消息容器滚动到底部（在下一个 DOM 更新周期执行，确保新消息已渲染）。
 */
function scrollToBottom(showAnswer = false) {
  nextTick(() => {
    const el = messagesEl.value
    if (!el) return
    el.scrollTop = el.scrollHeight
    // 完成回答或打开历史时，长引用列表不能把答案开头推到可视区域之外。
    const answer = showAnswer && el.querySelector('.msg:not(.user):last-child')
    if (answer) {
      const offset = answer.getBoundingClientRect().top - el.getBoundingClientRect().top
      if (offset < 0) el.scrollTop += offset - 16
    }
  })
}

/** 仅支持成对的加粗标记。所有片段均按纯文本插值，避免渲染外部 HTML。 */
function answerParts(text: string) {
  return text.split(/\*\*([^*\n]+)\*\*/g)
}

/**
 * 加载会话列表（GET /api/qa/sessions）。
 * 若当前存在选中会话，则用最新列表中的对应记录刷新 activeSession（同步标题、更新时间等）。
 */
async function loadSessions() {
  sessions.value = (await http.get('/api/qa/sessions')) || []
  if (activeSession.value) {
    const found = sessions.value.find((s) => s.id === activeSession.value.id)
    if (found) activeSession.value = found
  }
}

/**
 * 删除会话（P2-06 / T31）：二次确认后调用 DELETE /api/qa/sessions/{id} 清理该会话及其消息；
 * 删除的是当前会话时同步清空右侧消息区，并刷新会话列表与统计。
 */
async function removeSession(s: any) {
  try {
    await ElMessageBox.confirm(`确认删除会话「${s.title || '新会话'}」？删除后消息不可恢复。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/qa/sessions/${s.id}`)
    ElMessage.success('会话已删除')
    if (activeSession.value?.id === s.id) {
      activeSession.value = null
      messages.value = []
    }
    await loadSessions()
    await loadStats()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

/**
 * 加载知识空间列表（GET /api/kb/spaces），用于限定问答检索范围。
 */
async function loadSpaces() {
  spaces.value = (await http.get('/api/kb/spaces')) || []
}

/**
 * 加载问答统计指标（GET /api/qa/stats）。
 */
async function loadStats() {
  stats.value = (await http.get('/api/qa/stats')) || {}
  statsReady.value = true
}

/**
 * 加载问答页全部初始数据。
 * 并发执行 loadSessions / loadSpaces / loadStats，使用 Promise.allSettled 容错，
 * 任一失败时提示「部分问答数据加载失败」。
 */
async function loadAll() {
  loading.value = true
  try {
    const res = await Promise.allSettled([loadSessions(), loadSpaces(), loadStats()])
    if (res.some((r) => r.status === 'rejected')) ElMessage.error('部分问答数据加载失败')
  } finally {
    loading.value = false
  }
}

/**
 * 将后端返回的历史消息结构映射为页面消息模型，
 * 补充 toolStatus / streaming / error 等流式展示字段，保证渲染模板字段完整。
 * @param m 后端消息记录
 */
function mapLoadedMessage(m: any) {
  return {
    id: m.id,
    role: m.role,
    content: m.content || '',
    reasoning: m.reasoning || '',
    citations: Array.isArray(m.citations) ? m.citations : [],
    model: m.model || '',
    createdAt: m.createdAt || '',
    feedback: m.feedback || '',
    toolStatus: null as any,
    streaming: false,
    error: '',
  }
}

/**
 * 切换当前会话。
 * 流式生成期间禁止切换；切换后调用 GET /api/qa/sessions/:id/messages 加载历史消息并滚动到底部。
 * @param s 目标会话
 */
async function selectSession(s: any) {
  if (streaming.value) {
    ElMessage.warning('当前回答正在生成，请先停止或等待完成')
    return
  }
  activeSession.value = s
  try {
    const list = (await http.get(`/api/qa/sessions/${s.id}/messages`)) || []
    messages.value = list.map(mapLoadedMessage)
    scrollToBottom(true)
  } catch (e: any) {
    ElMessage.error(e?.message || '会话消息加载失败')
  }
}

/**
 * 新建会话。
 * 调用 POST /api/qa/sessions 创建标题为「新会话」的会话，清空当前消息与输入框，
 * 刷新会话列表并选中新建会话。
 */
async function newSession() {
  if (streaming.value) return
  try {
    const s = await http.post('/api/qa/sessions', { title: '新会话' })
    activeSession.value = s
    messages.value = []
    input.value = ''
    await loadSessions()
    activeSession.value = sessions.value.find((x) => x.id === s.id) || s
    ElMessage.success('已创建新会话')
  } catch (e: any) {
    ElMessage.error(e?.message || '创建会话失败')
  }
}

/**
 * 点击快捷问题：将问题填入输入框并立即发送。
 * @param q 快捷问题文本
 */
function askQuick(q: string) {
  if (streaming.value) return
  input.value = q
  send()
}

/**
 * 停止流式生成。
 * 调用 AbortController.abort() 中断 SSE 请求，复位 streaming 状态，
 * 并将最后一条仍在流式生成的助手消息标记为已停止（清理运行中的工具状态，空内容时填充提示文案）。
 */
function stopStreaming() {
  controller?.abort()
  controller = null
  streaming.value = false
  // 将最后一条仍在流式生成的助手消息标记为已停止
  const last = messages.value[messages.value.length - 1]
  if (last && last.role === 'assistant' && last.streaming) {
    last.streaming = false
    if (last.toolStatus && last.toolStatus.state === 'running') {
      last.toolStatus = { state: 'done', text: '已停止生成' }
    }
    if (!last.content && !last.error) last.content = '（已停止生成）'
  }
  ElMessage.info('已停止生成')
}

/**
 * 发送问题并接收流式回答（核心流程）。
 *
 * 步骤：
 * 1. 校验问题非空且当前未在生成中；清空输入框并生成本地时间戳；
 * 2. 向消息列表追加一条用户消息与一条占位的助手消息（streaming=true，toolStatus=连接中）；
 * 3. 组装请求体（question、topK，可选 sessionId / spaceId），创建 AbortController 用于中断；
 * 4. 调用 sseRequest POST /api/qa/ask 建立 SSE 流，按事件类型更新占位助手消息：
 *    - start：记录模型名，状态改为「正在检索知识库并生成回答...」；
 *    - tool ：status=running 更新检索进度文案；status=completed 显示命中知识片段数量；
 *    - delta：将增量文本追加到消息 content 并滚动到底部；
 *    - end  ：以完整内容覆盖（兜底增量），写入引用来源 citations、模型、时间、消息 ID，
 *             结束流式状态并清空工具状态；
 *    - error：记录错误信息，标记流式结束与失败状态；
 *    - start 时绑定服务端已创建的会话，兼容仅在 end 或 error 返回 sessionId 的服务；
 * 5. 异常捕获：请求或流读取失败时，将仍在流式的助手消息标记为失败并展示错误；
 * 6. finally：兜底结束流式状态、释放 controller，并刷新会话列表与统计（忽略刷新失败）。
 */
async function send() {
  const question = input.value.trim()
  if (!question || streaming.value) return
  if (!statsReady.value) {
    ElMessage.warning('请等待问答配置加载完成，若加载失败请刷新')
    return
  }
  input.value = ''
  const now = new Date()
  const pad = (n: number) => String(n).padStart(2, '0')
  const timeStr = `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())} ${pad(now.getHours())}:${pad(now.getMinutes())}:${pad(now.getSeconds())}`

  messages.value.push({ role: 'user', content: question, createdAt: timeStr })
  messages.value.push({
    role: 'assistant',
    content: '',
    reasoning: '',
    citations: [],
    model: '',
    createdAt: '',
    feedback: '',
    toolStatus: { state: 'running', text: '正在连接问答服务...' },
    streaming: true,
    error: '',
  })
  const msg = messages.value[messages.value.length - 1]
  scrollToBottom()
  streaming.value = true
  controller = new AbortController()
  const { signal } = controller

  try {
    const body: any = {
      question,
      topK: Number(topK.value) || 5,
    }
    if (activeSession.value?.id) body.sessionId = activeSession.value.id
    if (spaceId.value) body.spaceId = Number(spaceId.value)

    await sseRequest(
      '/api/qa/ask',
      body,
      (event, data) => {
        if (!msg.streaming || signal.aborted) return
        if (data?.sessionId && activeSession.value?.id !== data.sessionId && ['start', 'end', 'error'].includes(event)) {
          activeSession.value = { id: data.sessionId, title: question.slice(0, 30) }
        }
        if (event === 'start') {
          msg.model = data?.model || ''
          msg.toolStatus = { state: 'running', text: '正在检索知识库并生成回答...' }
        } else if (event === 'tool') {
          if (data?.status === 'running') {
            msg.toolStatus = { state: 'running', text: data?.message || '正在检索知识库...' }
          } else if (data?.status === 'completed') {
            const n = data?.hits ?? (Array.isArray(data?.citations) ? data.citations.length : 0)
            msg.toolStatus = { state: 'done', text: `已检索知识库，命中 ${n} 条知识片段` }
          }
        } else if (event === 'delta') {
          msg.content += data?.content || ''
          scrollToBottom()
        } else if (event === 'reasoning') {
          // 模型思考过程增量：累积到消息上，由折叠面板展示
          msg.reasoning = (msg.reasoning || '') + (data?.content || '')
          scrollToBottom()
        } else if (event === 'end') {
          msg.content = data?.content || msg.content
          if (data?.reasoning) msg.reasoning = data.reasoning
          msg.citations = Array.isArray(data?.citations) ? data.citations : msg.citations
          if (typeof data?.model === 'string') msg.model = data.model
          msg.createdAt = timeStr
          msg.id = data?.messageId || msg.id
          msg.streaming = false
          msg.toolStatus = null
          scrollToBottom(true)
        } else if (event === 'error') {
          msg.error = data?.message || '问答执行失败'
          msg.streaming = false
          msg.toolStatus = { state: 'failed', text: `错误码 ${data?.code ?? '—'}` }
          if (!msg.content) msg.content = ''
          scrollToBottom()
        }
      },
      signal,
    )
  } catch (e: any) {
    if (msg.streaming && !signal.aborted) {
      msg.streaming = false
      msg.error = e?.message || '问答请求失败'
      msg.toolStatus = { state: 'failed', text: '请求失败' }
    }
  } finally {
    if (!signal.aborted) {
      if (msg.streaming) {
        msg.streaming = false
        msg.error = '问答连接中断，未收到完整回答，请重试。'
        msg.toolStatus = { state: 'failed', text: '连接中断' }
        scrollToBottom()
      }
      streaming.value = false
      controller = null
    }
    try {
      await Promise.all([loadSessions(), loadStats()])
    } catch {
      // 忽略刷新失败
    }
  }
}

/**
 * 提交回答满意度反馈。
 * 仅已落库（有 id）且未反馈过的消息可提交；调用 POST /api/qa/feedback 上传 messageId、sessionId、rating，
 * 成功后本地标记反馈状态、提示用户并刷新统计。
 * @param m      助手消息对象
 * @param rating 评价：up（有用）/ down（待改进）
 */
async function sendFeedback(m: any, rating: 'up' | 'down') {
  if (!m.id || m.feedback) return
  try {
    await http.post('/api/qa/feedback', {
      messageId: m.id,
      sessionId: activeSession.value?.id,
      rating,
    })
    m.feedback = rating
    ElMessage.success(rating === 'up' ? '感谢反馈：已标记为有用' : '感谢反馈：已标记为待改进')
    loadStats()
  } catch (e: any) {
    ElMessage.error(e?.message || '反馈提交失败')
  }
}

// 页面挂载后加载会话、知识空间与统计数据
onMounted(loadAll)
</script>

<style scoped>
.qa-layout {
  display: grid;
  grid-template-columns: 250px minmax(0, 1fr);
  gap: 14px;
  align-items: stretch;
}
.qa-sessions {
  height: 660px;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.session-list {
  flex: 1;
  overflow-y: auto;
  margin: 0 -6px;
  padding: 0 6px;
}
.session-item {
  padding: 10px 11px;
  border-radius: 9px;
  cursor: pointer;
  border: 1px solid transparent;
  margin-bottom: 6px;
  transition: 0.15s;
}
.session-item:hover {
  background: #faf9ff;
  border-color: var(--line);
}
.session-item.active {
  background: #f5f2ff;
  border-color: #cfc4f8;
}
.session-title {
  font-size: 12.8px;
  color: var(--text);
  font-weight: 600;
}
.qa-chat {
  height: 660px;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  padding: 0;
}
.qa-chat-head {
  padding: 12px 16px;
  border-bottom: 1px solid var(--line);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}
.qa-messages {
  flex: 1;
  overflow-y: auto;
  padding: 16px;
  min-height: 0;
}
.citation-item summary {
  cursor: pointer;
  overflow-wrap: anywhere;
  color: var(--primary);
}
.citation-score {
  margin-left: 10px;
  white-space: nowrap;
  color: var(--text-2);
}
.citation-text {
  margin-top: 6px;
  overflow-wrap: anywhere;
}
.qa-welcome {
  height: 100%;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  padding: 20px;
}
.managed-notice {
  margin-bottom: 8px;
  color: var(--text-2);
  font-size: 12px;
  line-height: 1.6;
}
.qa-chat .chat-input-box {
  padding: 12px 16px 14px;
  border-top: 1px solid var(--line);
}
.tool-status {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--text-3);
  background: #faf9ff;
  border: 1px solid var(--line);
  border-radius: 6px;
  padding: 3px 8px;
  margin-bottom: 8px;
  width: fit-content;
}
.tool-status.failed {
  color: var(--red);
  border-color: #f7d4d6;
  background: #fff7f7;
}
.fb-btn {
  border: 1px solid var(--line);
  background: #fff;
  border-radius: 6px;
  font-size: 11px;
  padding: 2px 7px;
  cursor: pointer;
  color: var(--text-2);
}
.fb-btn:hover:not(:disabled) {
  border-color: var(--primary);
  color: var(--primary);
}
.fb-btn.active {
  border-color: var(--primary);
  background: var(--primary-soft);
  color: var(--primary);
  font-weight: 600;
}
.fb-btn:disabled {
  cursor: default;
  opacity: 0.75;
}
.typing-dots {
  display: inline-block;
  animation: blink 1s infinite;
}
.cursor-blink {
  animation: blink 0.9s infinite;
  color: var(--primary);
  margin-left: 2px;
}
@keyframes blink {
  0%,
  100% {
    opacity: 0.25;
  }
  50% {
    opacity: 1;
  }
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
</style>
