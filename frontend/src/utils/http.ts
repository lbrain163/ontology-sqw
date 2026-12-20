/**
 * HTTP 请求封装工具
 *
 * 职责：
 * 1. 统一为所有业务接口附加租户标识（X-Tenant-Id）与登录态 Bearer Token；
 * 2. 统一序列化 JSON 请求体（FormData 原样透传，用于文件上传）；
 * 3. 统一解析后端响应结构（{ code, message, data }），将业务错误转换为 ApiError；
 * 4. 统一处理 401 登录过期：清理本地登录态并跳转登录页。
 *
 * 后端约定：HTTP 2xx 且响应体 code 为 0（或非数字）视为成功，返回 data 字段。
 */

/**
 * 业务/网络错误类型
 * 继承自 Error，额外携带业务错误码 code 与 HTTP 状态码 status。
 * status 为 0 表示网络层异常（请求未到达服务端）。
 */
export class ApiError extends Error {
  code: number
  status: number

  constructor(code: number, message: string, status = 400) {
    super(message)
    this.code = code
    this.status = status
  }
}

/** 本地存储中保存登录 Token 的键名 */
export const TOKEN_KEY = 'ontology_token'
/** 本地存储中保存当前用户信息（JSON 字符串）的键名 */
export const USER_KEY = 'ontology_user'

/**
 * 构造鉴权请求头。
 * 从 localStorage 读取 Token，存在时返回 { Authorization: 'Bearer xxx' }，否则返回空对象。
 */
function authHeaders(): Record<string, string> {
  const token = localStorage.getItem(TOKEN_KEY)
  return token ? { Authorization: `Bearer ${token}` } : {}
}

/**
 * 401 未授权统一处理（登录过期）。
 * 副作用：清除本地 Token 与用户信息；若当前不在登录页则整页跳转到 /login。
 */
function handleUnauthorized() {
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(USER_KEY)
  if (!location.pathname.startsWith('/login')) {
    location.href = '/login'
  }
}

/**
 * 通用请求函数（所有 http.* 方法的底层实现）。
 *
 * @param url     请求地址（后端接口路径，如 /api/overview）
 * @param options fetch 配置项，支持 method、body、headers 等
 * @returns       解析后的业务数据（优先取响应 JSON 的 data 字段，否则返回整个 JSON）
 * @throws ApiError
 *   - 网络异常：code=50000，status=0
 *   - 401 登录过期：code=40100，status=401（同时触发 handleUnauthorized 清理并跳转）
 *   - 其他非 2xx 或业务 code !== 0：携带后端 code / message 抛出
 */
export async function request<T = any>(url: string, options: any = {}): Promise<T> {
  // 合并请求头：默认租户标识 → 鉴权头 → 调用方自定义头（后者可覆盖前者）
  const headers: Record<string, string> = {
    'X-Tenant-Id': 'default',
    ...authHeaders(),
    ...(options.headers || {}),
  }
  const u = JSON.parse(localStorage.getItem('ontology_user') || '{}')
  if (u?.roleCode === 'readonly' && options.method && options.method !== 'GET' && !['/api/graph/expand', '/api/auth/login'].includes(url)) {
    const { ElMessage } = await import('element-plus')
    ElMessage.info('访客账号仅可浏览，修改数据请联系管理员。')
    throw new ApiError(40300, '演示访客仅可浏览', 403)
  }
  let body = options.body
  // 非 FormData、非字符串的请求体统一按 JSON 序列化并补充 Content-Type
  if (body !== undefined && body !== null && !(body instanceof FormData) && typeof body !== 'string') {
    headers['Content-Type'] = 'application/json'
    body = JSON.stringify(body)
  }
  let res: Response
  try {
    res = await fetch(url, { ...options, headers, body })
  } catch (e: any) {
    // 网络层失败（断网、服务不可用、跨域失败等）
    throw new ApiError(50000, `网络请求失败：${e?.message || '服务不可用'}`, 0)
  }
  // 401 登录过期：清理登录态并跳转登录页，同时向上抛出错误
  if (res.status === 401) {
    handleUnauthorized()
    throw new ApiError(40100, '登录已过期，请重新登录', 401)
  }
  // 尝试解析 JSON 响应体；非 JSON（如空响应、纯文本）时置为 null
  let json: any = null
  try {
    json = await res.json()
  } catch {
    json = null
  }
  // HTTP 状态非 2xx 或业务 code 非 0，均视为失败
  if (!res.ok || (json && typeof json.code === 'number' && json.code !== 0)) {
    const msg = json?.message || `请求失败（HTTP ${res.status}）`
    throw new ApiError(json?.code ?? res.status, msg, res.status)
  }
  // 成功时优先返回 data 字段，无 data 字段则返回整个响应体
  return (json && json.data !== undefined ? json.data : json) as T
}

/**
 * 将查询参数对象拼接为 URL Query 字符串。
 * 自动忽略 undefined / null / 空字符串；返回形如 "?a=1&b=2"，无有效参数时返回空串。
 */
function buildQuery(params?: Record<string, any>) {
  if (!params) return ''
  const qs = new URLSearchParams()
  Object.keys(params).forEach((k) => {
    const v = params[k]
    if (v !== undefined && v !== null && v !== '') qs.append(k, String(v))
  })
  const s = qs.toString()
  return s ? `?${s}` : ''
}

/**
 * 业务 HTTP 方法集合，均基于 request 封装。
 * 泛型 T 为期望返回的 data 类型。
 */
export const http = {
  /** GET 请求：params 会被拼接为 URL 查询字符串 */
  get<T = any>(url: string, params?: Record<string, any>): Promise<T> {
    return request<T>(`${url}${buildQuery(params)}`, { method: 'GET' })
  },
  /** POST 请求：body 缺省时发送空对象 {} */
  post<T = any>(url: string, body?: any): Promise<T> {
    return request<T>(url, { method: 'POST', body: body === undefined ? {} : body })
  },
  /** PUT 请求：body 缺省时发送空对象 {} */
  put<T = any>(url: string, body?: any): Promise<T> {
    return request<T>(url, { method: 'PUT', body: body === undefined ? {} : body })
  },
  /** DELETE 请求 */
  del<T = any>(url: string): Promise<T> {
    return request<T>(url, { method: 'DELETE' })
  },
  /** 文件上传：以 multipart/form-data（FormData）提交，不进行 JSON 序列化 */
  upload<T = any>(url: string, formData: FormData): Promise<T> {
    return request<T>(url, { method: 'POST', body: formData })
  },
}
