<template>
  <!-- 登录页整体容器：左侧品牌介绍区 + 右侧账号登录表单 -->
  <div class="login-page">
    <div class="login-card">
      <!-- 左侧：品牌标识、平台价值说明与特性列表 -->
      <div class="login-left">
        <div>
          <div style="display: flex; align-items: center; gap: 10px; margin-bottom: 26px">
            <div style="width: 38px; height: 38px; border-radius: 11px; background: rgba(255, 255, 255, 0.18); display: flex; align-items: center; justify-content: center">
              <svg viewBox="0 0 24 24" fill="none" stroke="#fff" stroke-width="1.7" width="22" height="22">
                <circle cx="12" cy="5" r="2.4" /><circle cx="5" cy="18" r="2.4" /><circle cx="19" cy="18" r="2.4" />
                <path d="M12 7.4L6.4 15.8M12 7.4l5.6 8.4M7.4 18h9.2" />
              </svg>
            </div>
            <div>
              <div style="font-size: 14px; font-weight: 700">能源 Ontology 智能平台</div>
              <div style="font-size: 10.5px; opacity: 0.75; margin-top: 2px">ENERGY · ONTOLOGY · AGENT</div>
            </div>
          </div>
          <h1>以本体为基座<br />以 Agent 为入口</h1>
          <p>贯通能源运营「点位—设备—项目—客户」全链路知识资产，让数据、知识与智能体在同一语义底座上协同工作。</p>
          <div class="login-features">
            <div class="login-feature">◆ 本体建模与版本化图谱存储</div>
            <div class="login-feature">◆ 知识库切片向量化与溯源问答</div>
            <div class="login-feature">◆ 可视化 Agent 工作流编排与人工审核</div>
          </div>
        </div>
        <div style="font-size: 11.5px; opacity: 0.7; position: relative; z-index: 1">PoC 演示环境 · 能源运营业务口径 V1.4</div>
      </div>
      <!-- 右侧：登录表单区 -->
      <div class="login-right">
        <h2>欢迎登录</h2>
        <div class="login-sub">使用平台账号进入能源本体智能平台</div>
        <!-- 账号输入：支持回车提交 -->
        <div class="login-field">
          <label>账号</label>
          <input v-model="form.username" placeholder="请输入账号" autocomplete="username" @keydown.enter="submit" />
        </div>
        <!-- 密码输入：支持回车提交 -->
        <div class="login-field">
          <label>密码</label>
          <input v-model="form.password" type="password" placeholder="请输入密码" autocomplete="current-password" @keydown.enter="submit" />
        </div>
        <!-- 登录按钮：提交中禁用并显示加载文案 -->
        <button class="login-btn" :disabled="loading" @click="submit">{{ loading ? '登录中...' : '登 录' }}</button>
        <!-- 错误提示：展示校验或接口返回的登录失败原因 -->
        <div v-if="error" class="login-error">{{ error }}</div>
        <div class="login-tip">如需开通账号或重置密码，请联系管理员。</div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { http } from '../utils/http'
import { useAuthStore } from '../stores/auth'

const router = useRouter()
const route = useRoute()
const auth = useAuthStore()

const form = reactive({ username: '', password: '' })
/** 登录请求进行中标记，用于禁用按钮并显示加载文案 */
const loading = ref(false)
/** 登录错误提示文案 */
const error = ref('')

/**
 * 提交登录。
 * 流程：本地校验账号密码非空 → 调用 POST /api/auth/login → 将返回的 token 与 user 写入 auth store（同步持久化 localStorage）
 *      → 按路由 query.redirect 跳回原目标页面（无则跳转 /overview）。
 * 错误处理：接口失败时将后端错误信息展示在表单下方，并在 finally 中复位 loading。
 */
async function submit() {
  if (!form.username.trim() || !form.password) {
    error.value = '请输入账号和密码'
    return
  }
  loading.value = true
  error.value = ''
  try {
    const data = await http.post('/api/auth/login', { username: form.username.trim(), password: form.password })
    auth.setAuth(data.token, data.user)
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/overview'
    router.push(redirect)
  } catch (e: any) {
    error.value = e?.status === 401 ? '账号或密码错误' : (e?.message || '登录失败，请检查账号密码')
  } finally {
    loading.value = false
  }
}
</script>
