/**
 * 前端路由配置
 *
 * 路由结构：
 * - /login：登录页（public，无需登录即可访问）
 * - /：主布局 MainLayout，默认重定向到 /overview，其下所有子页面通过嵌套路由渲染在布局的 <router-view> 中
 * - 未匹配路径统一重定向到 /overview
 *
 * 页面 meta 约定：
 * - title：页面标题（用于浏览器标题与面包屑）
 * - page：原型页面编号（P0~P12）
 * - public：标记为公开页面，跳过登录校验
 */
import { createRouter, createWebHistory } from 'vue-router'
import MainLayout from '../layout/MainLayout.vue'
import Login from '../views/Login.vue'
import { useAuthStore } from '../stores/auth'

/** 路由表定义 */
const routes = [
  {
    path: '/login',
    name: 'login',
    // 登录页随入口加载，避免发布切换时再请求旧版本的登录分块。
    component: Login,
    meta: { title: '登录', public: true },
  },
  {
    path: '/',
    component: MainLayout,
    redirect: '/overview',
    children: [
      // 平台总览（P0）
      { path: 'overview', name: 'overview', component: () => import('../views/Overview.vue'), meta: { title: '平台总览', page: 'P0' } },
      // 知识图谱探索（P1）
      { path: 'graph', name: 'graph', component: () => import('../views/GraphExplorer.vue'), meta: { title: '知识图谱', page: 'P1' } },
      // 本体模型构建（P2）：专注 TBox 管理
      { path: 'ontology', name: 'ontology', component: () => import('../views/Ontology.vue'), meta: { title: '本体模型构建', page: 'P2' } },
      // 数据建模与 ABox（P8）：数据源接入 / AI 辅助建模 / 字段映射 / 同步任务
      { path: 'data-modeling', name: 'data-modeling', component: () => import('../views/DataSource.vue'), meta: { title: '数据建模与 ABox', page: 'P8' } },
      // 知识抽取（P3）
      { path: 'extract', name: 'extract', component: () => import('../views/Extraction.vue'), meta: { title: '知识抽取', page: 'P3' } },
      // 知识库管理（P4）
      { path: 'kb', name: 'kb', component: () => import('../views/KnowledgeBase.vue'), meta: { title: '知识库', page: 'P4' } },
      // 智能问答（P5）
      { path: 'qa', name: 'qa', component: () => import('../views/Qa.vue'), meta: { title: '智能问答', page: 'P5' } },
      // AI 工作台（P6）
      { path: 'workbench', name: 'workbench', component: () => import('../views/Workbench.vue'), meta: { title: 'AI 工作台', page: 'P6' } },
      // 本体应用（P7）
      { path: 'apps', name: 'apps', component: () => import('../views/Apps.vue'), meta: { title: '本体应用', page: 'P7' } },
      // 兼容旧地址：数据源配置与接入已并入「数据建模与 ABox」菜单
      { path: 'datasource', name: 'datasource', redirect: (to: any) => ({ path: '/data-modeling', query: to.query }) },
      // 质量中心（P9）
      { path: 'quality', name: 'quality', component: () => import('../views/Quality.vue'), meta: { title: '质量中心', page: 'P9' } },
      // 业务智能体（P10）
      { path: 'agents', name: 'agents', component: () => import('../views/Agents.vue'), meta: { title: '业务智能体', page: 'P10' } },
      // 运营与审计（P11）
      { path: 'audit', name: 'audit', component: () => import('../views/Audit.vue'), meta: { title: '运营与审计', page: 'P11' } },
      // 系统管理（P12）
      { path: 'system', name: 'system', component: () => import('../views/System.vue'), meta: { title: '系统管理', page: 'P12' } },
    ],
  },
  // 兜底路由：未匹配的任意路径重定向到平台总览
  { path: '/:pathMatch(.*)*', redirect: '/overview' },
]

/** 路由实例（基于 HTML5 History 模式） */
const router = createRouter({
  history: createWebHistory(),
  routes,
})

/**
 * 全局前置守卫：登录态校验与页面标题设置。
 *
 * 逻辑：
 * 1. 访问受保护页面时检查登录态，缺失则跳转登录页，并保留原目标地址；
 * 2. 已登录用户访问登录页或无权限的页面时，跳转到首个可访问页面；
 * 3. 放行时设置浏览器标题为「页面标题 · 能源 Ontology 智能平台」。
 *
 * @param to 即将进入的目标路由
 * @returns  true 放行，或返回重定向目标对象
 */
router.beforeEach((to) => {
  const auth = useAuthStore()
  if (!to.meta.public && !auth.isLogin) {
    return { path: '/login', query: { redirect: to.fullPath } }
  }
  // 使用匹配记录的规范路径，确保大小写、结尾斜线等不同写法应用同一规则。
  const path = to.matched[to.matched.length - 1]?.path || to.path
  if (auth.isLogin && (to.name === 'login' || !auth.canVisit(path))) {
    const first = router.getRoutes().find(record => record.meta.page && auth.canVisit(record.path))
    if (first) return { path: first.path }
    auth.logout()
    return { path: '/login' }
  }
  document.title = `${to.meta.title || '能源 Ontology 智能平台'} · 能源 Ontology 智能平台`
  return true
})

export default router
