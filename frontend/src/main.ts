/**
 * 应用入口文件
 *
 * 职责：创建 Vue 应用实例，依次注册 Pinia（状态管理）、Vue Router（路由）、
 * Element Plus（UI 组件库），并引入全局样式与 Vue Flow 样式，最后挂载到 #app 节点。
 */
import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
import './style.css'
import './components/auto/modeling.css'
import App from './App.vue'
import router from './router'

// 创建应用实例并注册插件：Pinia → Router → Element Plus
const app = createApp(App)
app.use(createPinia())
app.use(router)
app.use(ElementPlus)
// 挂载到 index.html 中的根节点
app.mount('#app')
