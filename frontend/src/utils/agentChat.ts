import { nextTick, onBeforeUnmount, ref, type Ref } from 'vue'
import { ElMessage } from 'element-plus'
import { http } from './http'
import { sseRequest } from './sse'

/** 智能体和本体应用使用相同的会话与 SSE 协议。 */
export function useAgentChat(type: 'biz' | 'app', managedModel: Ref<string | null>, refresh: () => void) {
  const chatOpen = ref(false)
  const agent = ref<any>(null)
  const chatMessages = ref<any[]>([])
  const chatInput = ref('')
  const chatStreaming = ref(false)
  const chatBodyEl = ref<HTMLElement | null>(null)
  const sessions = ref<any[]>([])
  const currentSessionId = ref(0)
  let controller: AbortController | null = null
  let selection = 0

  function scrollChat() {
    nextTick(() => {
      if (chatBodyEl.value) chatBodyEl.value.scrollTop = chatBodyEl.value.scrollHeight
    })
  }

  async function loadSessions(item: any) {
    if (!item?.id) return
    try {
      const list = await http.get('/api/agent/sessions', { agentType: type, agentId: item.id })
      if (agent.value?.id === item.id) sessions.value = list || []
    } catch {
      if (agent.value?.id === item.id) sessions.value = []
    }
  }

  function newSession() {
    if (chatStreaming.value) return
    selection++
    currentSessionId.value = 0
    chatMessages.value = []
    chatInput.value = ''
  }

  function openChat(item: any) {
    agent.value = item
    newSession()
    sessions.value = []
    chatOpen.value = true
    loadSessions(item)
  }

  function stopChat() {
    controller?.abort()
    controller = null
    chatStreaming.value = false
    const last = chatMessages.value[chatMessages.value.length - 1]
    if (last?.streaming) {
      last.streaming = false
      last.stopped = true
    }
  }

  function closeChat() {
    selection++
    stopChat()
    chatOpen.value = false
  }
  onBeforeUnmount(closeChat)

  async function openSession(s: any) {
    if (chatStreaming.value) return
    const request = ++selection
    try {
      const res = await http.get(`/api/agent/sessions/${s.id}/messages`)
      if (selection !== request) return
      currentSessionId.value = s.id
      chatMessages.value = res?.messages || []
      scrollChat()
    } catch (e: any) {
      if (selection === request) ElMessage.error(e?.message || '会话加载失败')
    }
  }

  async function sendChat() {
    const question = chatInput.value.trim()
    if (!question || chatStreaming.value || !agent.value || managedModel.value === null) return
    selection++
    chatInput.value = ''
    const item = agent.value
    const url = type === 'biz' ? `/api/agent/biz/${item.id}/chat` : `/api/apps/${item.id}/chat`
    // 托管模式仅由后端按当前会话查找有效历史，避免失败和中断消息再次传给模型。
    const payload: any = { question }
    if (currentSessionId.value) payload.sessionId = currentSessionId.value
    if (!managedModel.value) {
      payload.history = chatMessages.value.filter(m => m.content && !m.streaming && !m.error && !m.stopped)
        .slice(-6).map(({ role, content }) => ({ role, content }))
    }
    chatMessages.value.push({ role: 'user', content: question })
    chatMessages.value.push({ role: 'assistant', content: '', reasoning: '', streaming: true, toolCalls: [], skills: [] })
    const msg = chatMessages.value[chatMessages.value.length - 1]
    scrollChat()
    chatStreaming.value = true
    controller = new AbortController()
    const { signal } = controller

    function mergeTool(tool: any) {
      const id = tool.id || tool.name
      const old = msg.toolCalls.find((t: any) => (t.id || t.name) === id)
      if (old) Object.assign(old, tool)
      else msg.toolCalls.push(tool)
    }
    try {
      await sseRequest(url, payload, (event, data) => {
        if (signal.aborted || !msg.streaming) return
        if (data?.sessionId && ['start', 'error', 'end'].includes(event)) currentSessionId.value = Number(data.sessionId)
        if (event === 'delta') msg.content += data?.content || ''
        if (event === 'reasoning') msg.reasoning += data?.content || ''
        if (event === 'tool' && data) mergeTool(data)
        if ((event === 'skill' || event === 'end') && Array.isArray(data?.skills)) {
          for (const sk of data.skills) {
            if (!msg.skills.some((s: any) => s.name === sk.name)) msg.skills.push(sk)
          }
        }
        if (event === 'end') {
          if (data?.content) msg.content = data.content
          if (data?.reasoning) msg.reasoning = data.reasoning
          if (Array.isArray(data?.toolCalls)) data.toolCalls.forEach(mergeTool)
          if (!msg.content.trim()) msg.error = '没有收到回答，请重试'
          msg.streaming = false
        } else if (event === 'error') {
          msg.error = data?.message || '对话失败，请重试'
          msg.streaming = false
        }
        scrollChat()
      }, signal)
      if (!signal.aborted && msg.streaming) msg.error = '连接中断，未收到完整回答，请重试。'
    } catch (e: any) {
      if (!signal.aborted && msg.streaming) msg.error = e?.message || '对话失败，请重试'
    } finally {
      // 用户停止后可立即发送下一条，旧请求不能清理新请求的状态。
      if (!signal.aborted) {
        msg.streaming = false
        chatStreaming.value = false
        controller = null
        scrollChat()
        loadSessions(item)
        refresh()
      }
    }
  }

  return {
    chatOpen, agent, chatMessages, chatInput, chatBodyEl, chatStreaming, currentSessionId, sessions,
    newSession, loadSessions, openSession, openChat, closeChat, sendChat, stopChat,
  }
}
