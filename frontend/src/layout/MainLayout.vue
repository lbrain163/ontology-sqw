<template>
  <div class="layout">
    <!-- 左侧导航栏：品牌标识 + 分组菜单 + 环境说明 -->
    <aside class="sidebar">
      <div class="logo">
        <div class="logo-mark">
          <svg viewBox="0 0 24 24" fill="none" stroke="#fff" stroke-width="1.7" width="21" height="21">
            <circle cx="12" cy="5" r="2.4" /><circle cx="5" cy="18" r="2.4" /><circle cx="19" cy="18" r="2.4" />
            <path d="M12 7.4L6.4 15.8M12 7.4l5.6 8.4M7.4 18h9.2" />
          </svg>
        </div>
        <div>
          <div class="logo-name">Ontology 智能平台</div>
          <div class="logo-sub">ENERGY · AGENT · POC V1.0</div>
        </div>
      </div>

      <!-- 导航菜单分组渲染：按 navGroups 分组展示各功能模块入口 -->
      <div v-for="group in visibleGroups" :key="group.title" class="nav-group">
        <div class="nav-group-title">{{ group.title }}</div>
        <router-link
          v-for="item in group.items"
          :key="item.path"
          :to="item.path"
          class="nav-item"
          :class="{ active: isActive(item.path) }"
        >
          <span v-html="item.icon" style="display: inline-flex"></span>
          <span>{{ item.title }}</span>
        </router-link>
      </div>

      <div class="sidebar-foot">
        PoC 演示环境 · 真实服务探测<br />
        能源运营业务口径 V1.4
      </div>
    </aside>

    <div class="main">
      <!-- 顶部栏：面包屑、全局搜索、服务健康状态、快捷问答、用户菜单 -->
      <header class="topbar">
        <!-- 面包屑：显示当前路由页面标题 -->
        <div class="crumb">
          平台首页 <span class="sep">/</span> <b>{{ currentTitle }}</b>
        </div>
        <!-- 全局搜索框：回车触发 onSearch -->
        <div class="search">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8">
            <circle cx="11" cy="11" r="7" /><path d="M21 21l-4.3-4.3" />
          </svg>
          <input v-model="searchText" placeholder="搜索本体 / 知识 / 智能体 / 数据资产" @keydown.enter="onSearch" />
        </div>
        <div class="topbar-right">
          <!-- Agent 服务健康状态指示：由 loadHealth 定时探测 /api/health 更新 -->
          <div class="ai-status" :title="healthHint">
            <i class="ai-dot" :class="{ down: !healthOk }"></i>
            {{ healthOk ? 'Agent 服务正常' : '部分服务异常' }}
          </div>
          <span v-if="guest" style="font-size:12px;color:#64748b">访客 · 只读</span><button v-else class="btn btn-sm" @click="router.push('/qa')">✦ 立即问答</button>
          <!-- 用户头像：点击切换下拉菜单 -->
          <div class="avatar" @click="menuOpen = !menuOpen">{{ avatarText }}</div>
          <!-- 用户下拉菜单：展示用户信息与系统管理、操作审计、退出登录入口 -->
          <div v-if="menuOpen" class="avatar-menu" @click.stop>
            <div class="am-user">
              <div class="am-name">{{ auth.displayName }}</div>
              <div class="am-role">{{ auth.roleName }} · {{ auth.user?.org || '能源运营' }}</div>
            </div>
            <div v-if="!guest" class="am-item" @click="go('/system')">系统管理</div>
            <div v-if="!guest" class="am-item" @click="go('/audit')">操作审计</div>
            <div class="am-item" style="color: var(--red)" @click="logout">退出登录</div>
          </div>
        </div>
      </header>

      <!-- 主内容区：渲染子路由页面；点击内容区关闭用户下拉菜单 -->
      <main class="content" @click="menuOpen = false">
        <router-view />
      </main>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '../stores/auth'
import { http } from '../utils/http'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

/** 顶部全局搜索关键词 */
const searchText = ref('')
/** 用户下拉菜单是否展开 */
const menuOpen = ref(false)
/** Agent 服务健康状态（true=正常，false=异常） */
const healthOk = ref(true)
/** 健康状态悬浮提示文案（正常说明或异常组件列表） */
const healthHint = ref('')
/** 健康探测轮询定时器句柄 */
let timer: any = null

/** 当前页面标题：取自路由 meta.title，缺省为「平台总览」，用于顶部面包屑 */
const currentTitle = computed(() => String(route.meta.title || '平台总览'))
/** 头像展示文字：取用户显示名首字，缺省为「用」 */
const avatarText = computed(() => (auth.displayName || '用').slice(0, 1))

/** 生成菜单图标 SVG 字符串：将传入的 SVG 路径片段包装为统一尺寸与描边的 svg 标签 */
const icon = (path: string) => `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" width="16" height="16">${path}</svg>`

/** 侧边栏导航配置：按业务分组（工作台 / 知识基座 / 智能应用 / 治理与配置）定义菜单项路径、标题与图标 */
const navGroups = [
  {
    title: '工作台',
    items: [
      { path: '/overview', title: '平台总览', icon: icon('<rect x="3" y="3" width="7" height="7" rx="1"/><rect x="14" y="3" width="7" height="7" rx="1"/><rect x="3" y="14" width="7" height="7" rx="1"/><rect x="14" y="14" width="7" height="7" rx="1"/>') },
      { path: '/workbench', title: 'AI 工作台', icon: icon('<rect x="5" y="7" width="14" height="11" rx="3"/><path d="M12 4v3"/><circle cx="9.5" cy="12" r="1" fill="currentColor"/><circle cx="14.5" cy="12" r="1" fill="currentColor"/>') },
      { path: '/agents', title: '业务智能体', icon: icon('<path d="M12 2l2.4 5.4L20 8l-4 4 1 5.8L12 15l-5 2.8 1-5.8-4-4 5.6-.6L12 2z"/>') },
    ],
  },
  {
    title: '知识基座',
    items: [
      { path: '/graph', title: '知识图谱', icon: icon('<circle cx="12" cy="5" r="2.2"/><circle cx="5" cy="18" r="2.2"/><circle cx="19" cy="18" r="2.2"/><path d="M12 7.2L6.4 15.9M12 7.2l5.6 8.7M7.4 18h9.2"/>') },
      { path: '/ontology', title: '本体模型构建', icon: icon('<path d="M4 19.5V6a2 2 0 0 1 2-2h12a2 2 0 0 1 2 2v13.5"/><path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20"/><path d="M8 7h8M8 11h6"/>') },
      { path: '/extract', title: '知识抽取', icon: icon('<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6M8 13h8M8 17h5"/>') },
      { path: '/kb', title: '知识库', icon: icon('<path d="M4 19.5A2.5 2.5 0 0 1 6.5 17H20"/><path d="M6.5 2H20v20H6.5A2.5 2.5 0 0 1 4 19.5v-15A2.5 2.5 0 0 1 6.5 2z"/><path d="M9 7h6M9 11h6"/>') },
    ],
  },
  {
    title: '智能应用',
    items: [
      { path: '/qa', title: '智能问答', icon: icon('<path d="M21 11.5a8.5 8.5 0 0 1-8.5 8.5c-1.5 0-2.9-.35-4.1-1L3 20l1.05-4.2A8.5 8.5 0 1 1 21 11.5z"/><path d="M8.5 10.5h.01M12 10.5h.01M15.5 10.5h.01"/>') },
      { path: '/apps', title: '本体应用', icon: icon('<rect x="3" y="3" width="8" height="8" rx="1"/><rect x="13" y="3" width="8" height="8" rx="1"/><rect x="3" y="13" width="8" height="8" rx="1"/><rect x="13" y="13" width="8" height="8" rx="1"/>') },
      { path: '/audit', title: '运营与审计', icon: icon('<path d="M3 17l6-6 4 4 8-8"/><path d="M17 7h4v4"/>') },
    ],
  },
  {
    title: '治理与配置',
    items: [
      { path: '/datasource', title: '数据源配置与接入', icon: icon('<ellipse cx="12" cy="5" rx="8" ry="3"/><path d="M4 5v6c0 1.7 3.6 3 8 3s8-1.3 8-3V5"/><path d="M4 11v6c0 1.7 3.6 3 8 3s8-1.3 8-3v-6"/>') },
      { path: '/quality', title: '质量中心', icon: icon('<path d="M12 22s8-3.6 8-10V5l-8-3-8 3v7c0 6.4 8 10 8 10z"/><path d="M9 11.5l2 2 4-4"/>') },
      { path: '/system', title: '系统管理', icon: icon('<circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 3.6-6 8-6s8 2 8 6"/>') },
    ],
  },
]

/**
 * 判断导航项是否处于激活状态（与当前路由路径完全匹配）。
 * @param path 导航项目标路径
 */
const guest = computed(() => auth.user?.roleCode === 'readonly' || auth.user?.username === 'demo')
const visibleGroups = computed(() => !guest.value ? navGroups : navGroups.map(g => ({...g, items:g.items.filter(i => !['/system','/audit','/datasource','/qa'].includes(i.path))})).filter(g => g.items.length))
function isActive(path: string) {
  return route.path === path
}

/**
 * 探测后端核心服务健康状态。
 * 调用 GET /api/health，根据返回的 status 判断整体是否 UP，
 * 并汇总非 UP 组件名称写入 healthHint 作为悬浮提示；请求异常时标记为异常。
 */
async function loadHealth() {
  try {
    const data = await http.get('/api/health')
    healthOk.value = data?.status === 'UP'
    const down = (data?.components || []).filter((c: any) => c.status !== 'UP').map((c: any) => c.label)
    healthHint.value = healthOk.value ? '全部核心组件运行正常' : `异常组件：${down.join('、')}`
  } catch {
    healthOk.value = false
    healthHint.value = '健康探测失败'
  }
}

/**
 * 顶部搜索框回车处理：校验非空后给出检索提示（演示环境不跳转实际检索页）。
 */
function onSearch() {
  const q = searchText.value.trim()
  if (!q) {
    ElMessage.warning('请输入搜索关键词')
    return
  }
  ElMessage.success(`已检索“${q}”，可在知识库、本体模型与智能问答中查看匹配结果`)
}

/**
 * 菜单跳转：关闭用户下拉菜单并导航到指定路径。
 * @param path 目标路由路径
 */
function go(path: string) {
  menuOpen.value = false
  router.push(path)
}

/**
 * 退出登录：清空 auth store 与本地登录态，关闭菜单并跳转登录页。
 */
function logout() {
  auth.logout()
  menuOpen.value = false
  router.push('/login')
}

// 组件挂载后立即探测一次健康状态，并每 60 秒轮询刷新
onMounted(() => {
  loadHealth()
  timer = setInterval(loadHealth, 60000)
})
// 组件卸载前清理轮询定时器，避免内存泄漏
onBeforeUnmount(() => {
  if (timer) clearInterval(timer)
})
</script>
