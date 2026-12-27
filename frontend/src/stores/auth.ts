/**
 * 登录态 Pinia Store（auth）
 *
 * 管理当前登录用户的 Token 与用户信息：
 * - 初始化时从 localStorage 恢复登录态，刷新页面后仍保持登录；
 * - 提供 setAuth / logout 用于登录成功写入与退出登录清理；
 * - 提供 isLogin / displayName / roleName 等派生状态供布局与页面使用。
 *
 * 注意：与 utils/http.ts 使用相同的本地存储键（ontology_token / ontology_user）。
 */
import { defineStore } from 'pinia'

/** 本地存储中保存登录 Token 的键名 */
const TOKEN_KEY = 'ontology_token'
/** 本地存储中保存当前用户信息（JSON 字符串）的键名 */
const USER_KEY = 'ontology_user'

/**
 * 从 localStorage 读取并反序列化用户信息。
 * 解析失败（非法 JSON 或空值）时返回 null，避免初始化报错。
 */
function readUser() {
  try {
    return JSON.parse(localStorage.getItem(USER_KEY) || 'null')
  } catch {
    return null
  }
}

const MENU_KEY = 'ontology_hidden_menus'

function readHiddenMenus(): Record<string, string[]> {
  try {
    const data = JSON.parse(localStorage.getItem(MENU_KEY) || '{}')
    return Object.fromEntries(Object.entries(data).filter(([, paths]) => Array.isArray(paths))) as Record<string, string[]>
  } catch {
    return {}
  }
}

export function roleAllows(role: string, path: string) {
  if (path === '/system') return role === 'system'
  if (['/audit', '/datasource', '/qa'].includes(path)) return !!role && role !== 'readonly'
  return true
}

export const useAuthStore = defineStore('auth', {
  /** 状态：token 与 user 均从 localStorage 初始化，实现刷新后保持登录 */
  state: () => ({
    token: localStorage.getItem(TOKEN_KEY) || '',
    user: readUser() as any,
    hiddenMenus: readHiddenMenus(),
  }),
  /** 计算属性 */
  getters: {
    /** 需要完整的登录态，用户信息丢失时重新登录以取得当前角色。 */
    isLogin: (state) => !!state.token && !!state.user?.roleCode,
    /** 侧栏、头像菜单和直接访问均按角色判断，接口权限由服务端独立校验。 */
    canVisit: (state) => (path: string) => {
      const user = state.user
      if (!roleAllows(user?.roleCode, path)) return false
      // 保留内置管理员的配置入口。
      if (user?.username === 'admin' && path === '/system') return true
      return !state.hiddenMenus[user?.id]?.includes(path)
    },
    /** 展示用用户名：优先 name，其次 username，兜底「用户」 */
    displayName: (state) => state.user?.name || state.user?.username || '用户',
    /** 展示用角色名：优先 roleName，其次 roleCode，兜底空字符串 */
    roleName: (state) => state.user?.roleName || state.user?.roleCode || '',
  },
  /** 操作方法 */
  actions: {
    saveHiddenMenus(id: number, paths: string[]) {
      const next = { ...this.hiddenMenus }
      if (paths.length) next[id] = [...paths]
      else delete next[id]
      localStorage.setItem(MENU_KEY, JSON.stringify(next))
      this.hiddenMenus = next
    },
    /**
     * 写入登录态（登录成功后调用）。
     * 副作用：同时更新 store 状态与 localStorage（Token 与用户信息）。
     * @param token 后端返回的访问令牌
     * @param user  后端返回的用户信息对象
     */
    setAuth(token: string, user: any) {
      this.token = token
      this.user = user
      localStorage.setItem(TOKEN_KEY, token)
      localStorage.setItem(USER_KEY, JSON.stringify(user || {}))
    },
    /**
     * 退出登录：清空 store 状态并移除 localStorage 中的 Token 与用户信息。
     */
    logout() {
      this.token = ''
      this.user = null
      localStorage.removeItem(TOKEN_KEY)
      localStorage.removeItem(USER_KEY)
    },
  },
})
