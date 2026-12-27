<template>
  <!-- 系统管理页：用户 / 角色 / 系统参数 / 服务状态四个标签页 + 对应编辑弹窗 -->
  <div class="page">
    <!-- 页头：标题说明与刷新按钮（调用 loadAll 重新加载用户、角色、参数与健康状态） -->
    <div class="page-head">
      <div>
        <div class="page-title">系统管理</div>
        <div class="page-desc">管理平台账号、角色权限、系统参数与服务运行状态；内置管理员账号 admin 不可删除，支持用户密码重置与核心服务真实健康探测。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
      </div>
    </div>

    <!-- 概览 KPI 区：系统用户数、角色数、系统参数数、核心服务健康计数 -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">系统用户</div>
        <div class="kpi-value num">{{ users.length }}<small>人</small></div>
        <div class="kpi-foot">正常 {{ users.filter((u) => u.status === '正常').length }} 人</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">角色</div>
        <div class="kpi-value num">{{ roles.length }}<small>个</small></div>
        <div class="kpi-foot">RBAC 菜单与数据范围授权</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">系统参数</div>
        <div class="kpi-value num">{{ params.length }}<small>项</small></div>
        <div class="kpi-foot">平台运行配置项</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">核心服务</div>
        <div class="kpi-value num" :style="{ color: healthUpCount === healthTotal && healthTotal > 0 ? 'var(--green)' : 'var(--red)' }">{{ healthUpCount }}<small>/ {{ healthTotal }}</small></div>
        <div class="kpi-foot">整体状态 {{ health?.status || '—' }}</div>
      </div>
    </div>

    <!-- 主内容卡片：标签页切换用户管理 / 角色管理 / 系统参数 / 服务状态 -->
    <div class="card flush">
      <div class="tabs" style="margin: 0; padding: 0 14px">
        <div class="tab" :class="{ active: activeTab === 'users' }" @click="activeTab = 'users'">用户管理 <span class="muted">{{ users.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'roles' }" @click="activeTab = 'roles'">角色管理 <span class="muted">{{ roles.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'menus' }" @click="activeTab = 'menus'">菜单管理</div>
        <div class="tab" :class="{ active: activeTab === 'params' }" @click="activeTab = 'params'">系统参数 <span class="muted">{{ params.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'health' }" @click="activeTab = 'health'">服务状态</div>
      </div>

      <div style="padding: 14px 16px">
        <template v-if="activeTab === 'menus'">
          <div class="filter-bar mb12">
            <b>选择账号</b>
            <el-select v-model="menuUserId" filterable placeholder="搜索账号或姓名" style="width: 280px">
              <el-option v-for="u in users" :key="u.id" :value="u.id" :label="`${u.username} · ${u.name}`" />
            </el-select>
            <button class="btn btn-primary" :disabled="!menuUser" @click="saveMenus(false)">保存配置</button>
            <button class="btn" :disabled="!menuUser" @click="saveMenus(true)">恢复默认</button>
          </div>
          <p class="muted mb12">勾选要隐藏的菜单，保存后该账号也无法直接打开对应页面。配置仅在当前浏览器生效。</p>
          <el-tree v-if="menuUser" :key="menuUser.id" ref="menuTree" node-key="path" show-checkbox default-expand-all
            :data="menuGroups" :props="{ label: 'title', children: 'items' }" :expand-on-click-node="false"
            :default-checked-keys="auth.hiddenMenus[menuUser.id] || []" />
        </template>
        <!-- 用户管理标签页：本地关键词/状态筛选用户表格，支持新增、编辑、重置密码、删除（admin 不可删） -->
        <template v-if="activeTab === 'users'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <input v-model="userKeyword" class="txt w220" placeholder="搜索账号 / 姓名 / 组织 / 角色" />
            <select v-model="userStatusFilter" style="width: 120px">
              <option value="">全部状态</option>
              <option value="正常">正常</option>
              <option value="停用">停用</option>
            </select>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openUserModal()">＋ 新增用户</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>账号</th>
                  <th>姓名</th>
                  <th>组织</th>
                  <th>角色</th>
                  <th>数据范围</th>
                  <th>状态</th>
                  <th>创建时间</th>
                  <th style="width: 220px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="u in filteredUsers" :key="u.id">
                  <td class="mono bold" style="color: var(--text)">{{ u.username }}<span v-if="u.username === 'admin'" class="tag" style="margin-left: 6px">内置</span></td>
                  <td>{{ u.name }}</td>
                  <td>{{ u.org || '—' }}</td>
                  <td><span class="tag blue">{{ u.role }}</span></td>
                  <td>{{ u.scope }}</td>
                  <td><span class="tag" :class="u.status === '正常' ? 'green' : 'red'">{{ u.status }}</span></td>
                  <td class="fs12">{{ u.createdAt || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openUserModal(u)">编辑</button>
                      <button class="btn btn-xs btn-ghost" @click="resetPassword(u)">重置密码</button>
                      <button class="btn btn-xs btn-danger" :disabled="u.username === 'admin'" @click="removeUser(u)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!filteredUsers.length">
                  <td colspan="8"><div class="empty">暂无匹配的用户</div></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="note">初始密码和新密码至少需要 12 个字符。编辑时留空即可保留原密码。内置管理员账号不可删除。</div>
        </template>

        <!-- 角色管理标签页：RBAC 角色列表，支持新增、编辑、删除（角色下有用户时后端拒绝删除） -->
        <template v-if="activeTab === 'roles'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">角色定义菜单权限（menus）、数据范围（dataScope）与层级（level）；角色下存在用户时无法删除。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openRoleModal()">＋ 新增角色</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>角色编码</th>
                  <th>角色名称</th>
                  <th>菜单权限</th>
                  <th>数据范围</th>
                  <th>层级</th>
                  <th>说明</th>
                  <th style="width: 150px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in roles" :key="r.id">
                  <td class="mono">{{ r.code }}</td>
                  <td class="bold" style="color: var(--text)">{{ r.name }}</td>
                  <td style="max-width: 260px" class="fs12">{{ r.menus || '—' }}</td>
                  <td>{{ r.dataScope || '—' }}</td>
                  <td><span class="tag">{{ r.level || '—' }}</span></td>
                  <td style="max-width: 220px">{{ r.desc || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openRoleModal(r)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeRole(r)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!roles.length">
                  <td colspan="7"><div class="empty">暂无角色</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 系统参数标签页：平台级键值配置，支持新增、编辑、删除（修改记录审计日志） -->
        <template v-if="activeTab === 'params'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">系统参数用于保存平台级可调配置，修改会记录审计日志。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openParamModal()">＋ 新增参数</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>参数键</th>
                  <th>参数值</th>
                  <th>说明</th>
                  <th>更新时间</th>
                  <th style="width: 150px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="p in params" :key="p.id">
                  <td class="mono bold" style="color: var(--text)">{{ p.paramKey }}</td>
                  <td class="mono fs12" style="max-width: 420px; word-break: break-all">{{ p.paramValue }}</td>
                  <td style="max-width: 240px">{{ p.description || '—' }}</td>
                  <td class="fs12">{{ p.updatedAt || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openParamModal(p)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeParam(p)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!params.length">
                  <td colspan="5"><div class="empty">暂无系统参数</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 服务状态标签页：展示核心组件健康探测结果，支持点击「重新探测」调用 loadHealth -->
        <template v-if="activeTab === 'health'">
          <div class="row-between mb12">
            <div class="row">
              <span class="tag" :class="health?.status === 'UP' ? 'green' : 'red'">{{ health?.status || '—' }}</span>
              <span class="muted fs12">探测时间：{{ health?.time || '—' }} · 版本 {{ health?.version || '—' }}</span>
            </div>
            <button class="btn btn-sm" :disabled="healthLoading" @click="loadHealth">{{ healthLoading ? '探测中...' : '重新探测' }}</button>
          </div>
          <div v-if="health?.components?.length" class="health-list">
            <div v-for="c in health.components" :key="c.name" class="health-item" :class="{ down: c.status !== 'UP' }">
              <div class="health-top">
                <span class="health-name">{{ c.label || c.name }}</span>
                <span class="tag" :class="c.status === 'UP' ? 'green' : 'red'">{{ c.status === 'UP' ? 'UP' : 'DOWN' }}</span>
              </div>
              <div class="health-detail">{{ c.detail || '' }}</div>
              <div class="health-detail" style="margin-top: 4px">耗时 {{ c.latencyMs }} ms · 组件 {{ c.name }}</div>
            </div>
          </div>
          <div v-else class="empty">暂无探测结果</div>
          <div class="note">探测项包括 MySQL、Redis、Fuseki、pgvector、MinIO、Tika 与 ai-service；若部分组件异常，请检查 docker compose 容器状态与 .env 配置。</div>
        </template>
      </div>
    </div>

    <!-- 用户新增/编辑弹窗：提交调用 submitUser（POST 新增 / PUT 更新） -->
    <Modal v-model="userModal" :title="userForm.id ? '编辑用户' : '新增用户'" width="wide">
      <div class="form-grid">
        <div class="field"><label>账号 *</label><input v-model="userForm.username" class="txt" :disabled="userForm.id > 0 && userForm.username === 'admin'" placeholder="登录账号" /></div>
        <div class="field"><label>姓名 *</label><input v-model="userForm.name" class="txt" /></div>
        <div class="field"><label>组织</label><input v-model="userForm.org" class="txt" placeholder="如 能源运营中心" /></div>
        <div class="field">
          <label>角色</label>
          <select v-model="userForm.roleCode">
            <option v-for="r in roles" :key="r.id" :value="r.code">{{ r.name }}（{{ r.code }}）</option>
          </select>
        </div>
        <div class="field">
          <label>数据范围</label>
          <select v-model="userForm.scope">
            <option>全部数据</option><option>授权项目</option><option>授权站点</option><option>仅本人</option>
          </select>
        </div>
        <div class="field"><label>状态</label><select v-model="userForm.status"><option>正常</option><option>停用</option></select></div>
        <div class="field full">
          <label>{{ userForm.id ? '新密码（留空保持不变）' : '初始密码 *' }}</label>
          <input v-model="userForm.password" class="txt" type="password" autocomplete="new-password" :required="!userForm.id" placeholder="至少 12 个字符" />
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="userModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitUser">保存</button>
      </template>
    </Modal>

    <!-- 角色新增/编辑弹窗：提交调用 submitRole（POST 新增 / PUT 更新） -->
    <Modal v-model="roleModal" :title="roleForm.id ? '编辑角色' : '新增角色'" width="wide">
      <div class="form-grid">
        <div class="field"><label>角色编码 *</label><input v-model="roleForm.code" class="txt mono" placeholder="如 biz_user" /></div>
        <div class="field"><label>角色名称 *</label><input v-model="roleForm.name" class="txt" placeholder="如 业务用户" /></div>
        <div class="field full"><label>菜单权限（逗号分隔）</label><input v-model="roleForm.menus" class="txt" placeholder="如 总览,图谱,问答,应用" /></div>
        <div class="field"><label>数据范围</label><input v-model="roleForm.dataScope" class="txt" placeholder="如 授权项目" /></div>
        <div class="field"><label>层级</label><select v-model="roleForm.level"><option>平台级</option><option>租户级</option><option>项目级</option><option>个人级</option></select></div>
        <div class="field full"><label>说明</label><input v-model="roleForm.desc" class="txt" /></div>
      </div>
      <template #footer>
        <button class="btn" @click="roleModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitRole">保存</button>
      </template>
    </Modal>

    <!-- 系统参数新增/编辑弹窗：提交调用 submitParam（POST 新增 / PUT 更新） -->
    <Modal v-model="paramModal" :title="paramForm.id ? '编辑系统参数' : '新增系统参数'" width="wide">
      <div class="form-grid">
        <div class="field full"><label>参数键 *</label><input v-model="paramForm.paramKey" class="txt mono" placeholder="如 qa.default.topK" /></div>
        <div class="field full"><label>参数值 *</label><textarea v-model="paramForm.paramValue" class="txt mono" rows="3"></textarea></div>
        <div class="field full"><label>说明</label><input v-model="paramForm.description" class="txt" /></div>
      </div>
      <template #footer>
        <button class="btn" @click="paramModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitParam">保存</button>
      </template>
    </Modal>
  </div>
</template>

<script setup lang="ts">
import { computed, inject, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { roleAllows, useAuthStore } from '../stores/auth'
import type { ElTree } from 'element-plus'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'

/** 页面数据加载中标记 */
const loading = ref(false)
/** 弹窗表单提交中标记，用于禁用保存按钮 */
const busy = ref(false)
/** 当前激活的标签页：users / roles / params / health */
const activeTab = ref('users')

/** 系统用户列表（GET /api/system/users） */
const users = ref<any[]>([])
const auth = useAuthStore()
const router = useRouter()
const navGroups = inject<{ title: string; items: { title: string; path: string }[] }[]>('navGroups')!
const menuUserId = ref(auth.user.id)
const menuUser = computed(() => users.value.find(u => u.id === menuUserId.value))
const menuTree = ref<InstanceType<typeof ElTree>>()
const menuGroups = computed(() => {
  const user = menuUser.value
  if (!user) return []
  return navGroups.map(group => {
    const items = group.items.map(({ title, path }) => {
      const reason = !roleAllows(user.roleCode, path) ? '角色无权限'
        : user.username === 'admin' && path === '/system' ? '管理员保留入口' : ''
      return { path, title: reason ? `${title}（${reason}）` : title, disabled: !!reason }
    })
    return { title: group.title, path: group.title, items, disabled: items.every(item => item.disabled) }
  })
})

function saveMenus(reset: boolean) {
  const user = menuUser.value
  if (!user || !menuTree.value) return
  const checked = reset ? [] : menuTree.value.getCheckedKeys(true)
  const items = menuGroups.value.flatMap(group => group.items)
  const hidden = items.filter(item => !item.disabled && checked.includes(item.path)).map(item => item.path)
  if (!items.some(item => roleAllows(user.roleCode, item.path) && !hidden.includes(item.path))) {
    ElMessage.warning('请至少保留一个该账号可访问的菜单')
    return
  }
  try {
    auth.saveHiddenMenus(user.id, hidden)
  } catch {
    ElMessage.error('无法保存配置，请检查浏览器本地存储权限或剩余空间')
    return
  }
  if (reset) menuTree.value.setCheckedKeys([])
  ElMessage.success(reset ? '已恢复角色默认菜单' : '菜单配置已保存')
  if (!auth.canVisit('/system')) router.replace('/overview')
}
/** 角色列表（GET /api/system/roles） */
const roles = ref<any[]>([])
/** 系统参数列表（GET /api/system/params） */
const params = ref<any[]>([])
/** 核心服务健康探测结果（GET /api/health） */
const health = ref<any>(null)
/** 健康探测进行中标记 */
const healthLoading = ref(false)

/** 用户列表本地筛选关键词 */
const userKeyword = ref('')
/** 用户列表本地状态筛选（正常 / 停用 / 空=全部） */
const userStatusFilter = ref('')

/**
 * 用户列表本地过滤结果（不请求后端）：
 * 先按状态精确过滤，再按关键词模糊匹配账号、姓名、组织、角色、数据范围。
 */
const filteredUsers = computed(() => {
  const kw = userKeyword.value.trim().toLowerCase()
  return users.value.filter((u) => {
    if (userStatusFilter.value && u.status !== userStatusFilter.value) return false
    if (!kw) return true
    return [u.username, u.name, u.org, u.role, u.scope].some((v) => String(v || '').toLowerCase().includes(kw))
  })
})

/** 健康探测组件总数 */
const healthTotal = computed(() => health.value?.components?.length || 0)
/** 健康探测中状态为 UP 的组件数量 */
const healthUpCount = computed(() => (health.value?.components || []).filter((c: any) => c.status === 'UP').length)

/**
 * 重新探测核心服务健康状态。
 * 调用 GET /api/health 更新 health；失败时弹出错误提示，并在 finally 中复位 healthLoading。
 */
async function loadHealth() {
  healthLoading.value = true
  try {
    health.value = await http.get('/api/health')
  } catch (e: any) {
    ElMessage.error(e?.message || '健康探测失败')
  } finally {
    healthLoading.value = false
  }
}

/**
 * 加载系统管理全部数据。
 * 并发请求用户、角色、系统参数与健康探测四个接口，使用 Promise.allSettled 容错：
 * 成功的接口更新对应状态，任一失败时提示「部分系统管理数据加载失败」。
 */
async function loadAll() {
  loading.value = true
  try {
    const res = await Promise.allSettled([
      http.get('/api/system/users'),
      http.get('/api/system/roles'),
      http.get('/api/system/params'),
      http.get('/api/health'),
    ])
    if (res[0].status === 'fulfilled') users.value = res[0].value || []
    if (res[1].status === 'fulfilled') roles.value = res[1].value || []
    if (res[2].status === 'fulfilled') params.value = res[2].value || []
    if (res[3].status === 'fulfilled') health.value = res[3].value
    if (res.some((r) => r.status === 'rejected')) ElMessage.error('部分系统管理数据加载失败')
  } finally {
    loading.value = false
  }
}

// 用户
function validNewPassword(value: string) {
  return (value?.trim().length ?? 0) >= 12
}

/** 用户弹窗显隐状态 */
const userModal = ref(false)
/** 用户表单数据：id=0 表示新增，非 0 表示编辑 */
const userForm = reactive<any>({ id: 0, username: '', name: '', org: '', roleCode: 'biz_user', scope: '授权项目', status: '正常', password: '' })

/**
 * 打开用户弹窗。
 * 传入用户对象时回填为编辑态（密码留空），未传则为新增态；
 * 新增时角色默认优先匹配 biz_user 角色，其次取角色列表首项。
 * @param u 可选，待编辑的用户记录
 */
function openUserModal(u?: any) {
  Object.assign(userForm, {
    id: u?.id || 0,
    username: u?.username || '',
    name: u?.name || '',
    org: u?.org || '',
    roleCode: u?.roleCode || roles.value.find((r) => r.code === 'biz_user')?.code || roles.value[0]?.code || 'biz_user',
    scope: u?.scope || '授权项目',
    status: u?.status || '正常',
    password: '',
  })
  userModal.value = true
}

/**
 * 提交用户表单。
 * 校验账号与姓名非空 → 按 id 判断新增（POST /api/system/users）或更新（PUT /api/system/users/:id）
 * → 成功后关闭弹窗并刷新全部数据；失败弹出错误提示。
 */
async function submitUser() {
  if (!userForm.username.trim() || !userForm.name.trim()) {
    ElMessage.warning('请填写账号与姓名')
    return
  }
  if ((!userForm.id || userForm.password.trim()) && !validNewPassword(userForm.password)) {
    ElMessage.warning('密码至少需要 12 个字符')
    return
  }
  busy.value = true
  try {
    const payload = { ...userForm, username: userForm.username.trim(), name: userForm.name.trim() }
    if (userForm.id) await http.put(`/api/system/users/${userForm.id}`, payload)
    else await http.post('/api/system/users', payload)
    userForm.password = ''
    ElMessage.success('用户已保存')
    userModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 重置用户密码。
 * 确认新密码后调用 POST /api/system/users/:id/reset-password。
 * @param u 目标用户
 */
async function resetPassword(u: any) {
  let pwd = ''
  try {
    const res = await ElMessageBox.prompt(`为用户「${u.username}」设置新密码`, '重置密码', {
      confirmButtonText: '确认重置',
      cancelButtonText: '取消',
      inputType: 'password',
      inputValidator: (value: string) => validNewPassword(value) || '密码至少需要 12 个字符',
      inputPlaceholder: '至少 12 个字符',
    })
    if (typeof res === 'string' || !validNewPassword(res.value)) return
    pwd = res.value
  } catch {
    return
  }
  try {
    await http.post(`/api/system/users/${u.id}/reset-password`, { password: pwd })
    ElMessage.success('密码已重置')
  } catch (e: any) {
    ElMessage.error(e?.message || '重置失败')
  }
}

/**
 * 删除用户。
 * 先二次确认，再调用 DELETE /api/system/users/:id，成功后刷新数据；admin 内置账号在后端会被拒绝删除。
 * @param u 目标用户
 */
async function removeUser(u: any) {
  try {
    await ElMessageBox.confirm(`确认删除用户「${u.username}（${u.name}）」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/system/users/${u.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 角色
/** 角色弹窗显隐状态 */
const roleModal = ref(false)
/** 角色表单数据：id=0 表示新增，非 0 表示编辑 */
const roleForm = reactive<any>({ id: 0, code: '', name: '', menus: '', dataScope: '', level: '租户级', desc: '' })

/**
 * 打开角色弹窗：传入角色对象为编辑态并回填字段，否则为新增态。
 * @param r 可选，待编辑的角色记录
 */
function openRoleModal(r?: any) {
  Object.assign(roleForm, {
    id: r?.id || 0,
    code: r?.code || '',
    name: r?.name || '',
    menus: r?.menus || '',
    dataScope: r?.dataScope || '',
    level: r?.level || '租户级',
    desc: r?.desc || '',
  })
  roleModal.value = true
}

/**
 * 提交角色表单。
 * 校验角色编码与名称非空 → 按 id 新增（POST /api/system/roles）或更新（PUT /api/system/roles/:id）
 * → 成功后关闭弹窗并刷新全部数据。
 */
async function submitRole() {
  if (!roleForm.code.trim() || !roleForm.name.trim()) {
    ElMessage.warning('请填写角色编码与名称')
    return
  }
  busy.value = true
  try {
    const payload = { ...roleForm, code: roleForm.code.trim(), name: roleForm.name.trim() }
    if (roleForm.id) await http.put(`/api/system/roles/${roleForm.id}`, payload)
    else await http.post('/api/system/roles', payload)
    ElMessage.success('角色已保存')
    roleModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 删除角色：二次确认后调用 DELETE /api/system/roles/:id，成功后刷新数据；
 * 若角色下仍存在用户，后端会拒绝删除并返回错误信息。
 * @param r 目标角色
 */
async function removeRole(r: any) {
  try {
    await ElMessageBox.confirm(`确认删除角色「${r.name}（${r.code}）」？若角色下仍有用户将无法删除。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/system/roles/${r.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 参数
/** 系统参数弹窗显隐状态 */
const paramModal = ref(false)
/** 系统参数表单数据：id=0 表示新增，非 0 表示编辑 */
const paramForm = reactive<any>({ id: 0, paramKey: '', paramValue: '', description: '' })

/**
 * 打开系统参数弹窗：传入参数对象为编辑态并回填，否则为新增态。
 * @param p 可选，待编辑的系统参数记录
 */
function openParamModal(p?: any) {
  Object.assign(paramForm, { id: p?.id || 0, paramKey: p?.paramKey || '', paramValue: p?.paramValue || '', description: p?.description || '' })
  paramModal.value = true
}

/**
 * 提交系统参数表单。
 * 校验参数键非空 → 按 id 新增（POST /api/system/params）或更新（PUT /api/system/params/:id）
 * → 成功后关闭弹窗并刷新全部数据。
 */
async function submitParam() {
  if (!paramForm.paramKey.trim()) {
    ElMessage.warning('请填写参数键')
    return
  }
  busy.value = true
  try {
    const payload = { ...paramForm, paramKey: paramForm.paramKey.trim() }
    if (paramForm.id) await http.put(`/api/system/params/${paramForm.id}`, payload)
    else await http.post('/api/system/params', payload)
    ElMessage.success('系统参数已保存')
    paramModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 删除系统参数：二次确认后调用 DELETE /api/system/params/:id，成功后刷新数据。
 * @param p 目标系统参数
 */
async function removeParam(p: any) {
  try {
    await ElMessageBox.confirm(`确认删除系统参数「${p.paramKey}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/system/params/${p.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 页面挂载后加载系统管理全部数据
onMounted(loadAll)
</script>
