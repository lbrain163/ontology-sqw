/**
 * SSE（Server-Sent Events）流式请求工具
 *
 * 背景：浏览器原生 EventSource 仅支持 GET，无法携带请求体与自定义头，
 * 因此这里基于 fetch + ReadableStream 手工解析 text/event-stream 响应。
 *
 * 使用场景：智能问答 /api/qa/ask 的流式回答（start / tool / delta / end / error 事件）。
 *
 * 协议解析规则：
 * - 以空行（\n\n）分隔事件块；
 * - 块内 `event:` 行指定事件名（缺省为 message），`data:` 行可多行拼接；
 * - 以 `:` 开头的行视为注释忽略；
 * - data 内容尝试按 JSON 解析，失败则保留原始字符串。
 */
import { TOKEN_KEY } from './http'

/**
 * 发起 SSE 流式请求。
 *
 * @param url      请求地址（POST 方式）
 * @param body     请求体对象，会被 JSON 序列化
 * @param onEvent  事件回调，参数为 (事件名, 已解析的数据)；回调内部异常会被捕获并打印，不影响流继续读取
 * @param signal   可选 AbortSignal，用于主动中断流（如用户点击「停止生成」）
 * @returns        流读取完成（或被动中断）时 resolve 的 Promise
 * @throws Error
 *   - 网络连接失败（非 AbortError）："连接服务失败：..."
 *   - 401 登录过期：清理本地登录态并跳转 /login，同时抛出 "登录已过期，请重新登录"
 *   - HTTP 非 2xx：优先取响应 JSON 的 message，否则 "请求失败（HTTP xxx）"
 *   - 浏览器不支持流式响应体：抛出 "浏览器不支持流式响应"
 *   - 读取过程中出现非 Abort 异常：原样向上抛出
 */
export async function sseRequest(
  url: string,
  body: any,
  onEvent: (event: string, data: any) => void,
  signal?: AbortSignal,
): Promise<void> {
  const token = localStorage.getItem(TOKEN_KEY)
  // 组装请求头：JSON 请求体 + 期望 SSE 响应 + 租户标识 + 可选鉴权头
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Accept: 'text/event-stream',
    'X-Tenant-Id': 'default',
  }
  if (token) headers.Authorization = `Bearer ${token}`

  let res: Response
  try {
    res = await fetch(url, {
      method: 'POST',
      headers,
      body: JSON.stringify(body || {}),
      signal,
    })
  } catch (e: any) {
    // 用户主动中断（AbortError）视为正常结束，不抛错
    if (e?.name === 'AbortError') return
    throw new Error(`连接服务失败：${e?.message || '网络异常'}`)
  }
  // 401：登录态失效，清理本地存储并整页跳转登录页
  if (res.status === 401) {
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem('ontology_user')
    if (!location.pathname.startsWith('/login')) location.href = '/login'
    throw new Error('登录已过期，请重新登录')
  }
  // 非 2xx 响应：尝试从 JSON 错误体中提取 message
  if (!res.ok) {
    let msg = `请求失败（HTTP ${res.status}）`
    try {
      const json = await res.json()
      if (json?.message) msg = json.message
    } catch {
      // ignore
    }
    throw new Error(msg)
  }
  // 流式读取依赖 ReadableStream，不支持则无法继续
  if (!res.body) throw new Error('浏览器不支持流式响应')

  const reader = res.body.getReader()
  const decoder = new TextDecoder('utf-8')
  // 跨 chunk 的文本缓冲，用于拼接被网络分包截断的事件块
  let buffer = ''

  /**
   * 解析并派发单个 SSE 事件块。
   * 提取 event 名与多行 data，尝试 JSON 解析后回调 onEvent。
   */
  const dispatch = (block: string) => {
    const lines = block.split('\n')
    let event = 'message'
    const dataLines: string[] = []
    for (const raw of lines) {
      // 去除行尾 \r，兼容 CRLF 换行
      const line = raw.endsWith('\r') ? raw.slice(0, -1) : raw
      if (!line || line.startsWith(':')) continue
      if (line.startsWith('event:')) event = line.slice(6).trim()
      else if (line.startsWith('data:')) {
        let d = line.slice(5)
        if (d.startsWith(' ')) d = d.slice(1)
        dataLines.push(d)
      }
    }
    // 无 data 行的事件块直接忽略（如心跳注释）
    if (!dataLines.length) return
    const rawData = dataLines.join('\n')
    let data: any = rawData
    try {
      data = JSON.parse(rawData)
    } catch {
      // keep raw string
    }
    try {
      onEvent(event, data)
    } catch (e) {
      // 业务回调异常不影响后续事件读取
      console.error('SSE handler error', e)
    }
  }

  try {
    while (true) {
      const { value, done } = await reader.read()
      if (done) break
      // 流式解码，并统一换行为 \n，便于按 \n\n 切分事件块
      // CR 和 LF 可能落入不同网络分包，拼接后再统一换行。
      buffer = (buffer + decoder.decode(value, { stream: true })).replace(/\r\n/g, '\n')
      // 循环消费缓冲区中所有完整的事件块
      let idx = buffer.indexOf('\n\n')
      while (idx >= 0) {
        const block = buffer.slice(0, idx)
        buffer = buffer.slice(idx + 2)
        if (block.trim()) dispatch(block)
        idx = buffer.indexOf('\n\n')
      }
    }
    // 流结束：刷新解码器残留字节并派发缓冲区剩余内容
    buffer += decoder.decode()
    if (buffer.trim()) dispatch(buffer)
  } catch (e: any) {
    // 主动中断（Abort）视为正常结束；其他读取异常继续向上抛出
    if (e?.name === 'AbortError' || signal?.aborted) return
    throw e
  }
}
