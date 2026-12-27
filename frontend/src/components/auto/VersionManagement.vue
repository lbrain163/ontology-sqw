<template>
  <!-- 版本管理：新建版本、发布（生成模型快照并写入 Fuseki Schema 命名图）、回滚（恢复快照并重写 Schema） -->
  <div>
    <div class="ao">
      <p v-if="publishError" role="alert">{{ publishError }}</p>
      <p v-for="v in versions.filter(v => v.canRecover)" :key="v.id" role="alert">版本 {{ v.version }} 的{{ v.recoveryAction === 'rollback' ? '回滚' : '发布' }}尚未完成，请重试以恢复。</p>
    </div>

    <!-- 版本改动弹窗：展示数据源建模草稿的数据源、来源表以及对象/属性/关系变更明细 -->
    <Modal :model-value="!!draft" title="版本改动" @update:model-value="draft = undefined">
      <div v-if="draft" class="ao">
        <b>{{ draft.sourceName }} · {{ draft.state }} · {{ draft.tables.length }} 张表</b>
        <details><summary>查看来源表</summary>{{ draft.tables.join('、') }}</details>
        <ChangeList :changes="draft.changes" :objects="objects" />
      </div>
      <template #footer>
        <button class="btn" @click="draft = undefined">关闭</button>
        <button v-if="draft?.state === '草稿'" class="btn btn-primary" @click="reviewAgain">重新匹配并审核</button>
      </template>
    </Modal>

    <Modal v-model="versionModal" title="新建本体版本" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>版本号 *</label>
          <input v-model="versionForm.version" class="txt" placeholder="如 V1.5" />
        </div>
        <div class="field">
          <label>更新说明</label>
          <input v-model="versionForm.note" class="txt" placeholder="本次版本变更摘要" />
        </div>
      </div>
      <div class="note">新建版本默认为「草稿」状态；点击发布后将生成当前模型快照并写入 Fuseki。</div>
      <template #footer>
        <button class="btn" @click="versionModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitVersion">创建版本</button>
      </template>
    </Modal>

    <div class="filter-bar" style="margin-bottom: 12px">
      <span class="muted fs12">发布版本会生成完整模型快照并写入 Fuseki schema 与 urn:ontology:schema_v{version} 命名图；回滚会恢复快照并重写 Schema。</span>
      <span style="flex: 1"></span>
      <button class="btn btn-sm btn-primary" @click="openVersionModal">＋ 新建版本</button>
    </div>
    <!-- 发布后引导：TBox 发布完成后，提示配置字段映射并同步 ABox 实例 -->
    <div class="row-between wrap" style="margin-bottom: 12px; padding: 10px 12px; border: 1px solid var(--line); border-radius: 10px; background: #fbfaff">
      <span class="fs13">
        <template v-if="lastPublished">版本 {{ lastPublished }} 已发布，</template>
        <template v-else>TBox 发布后，</template>
        继续配置字段映射并同步 ABox 实例。
      </span>
      <button class="btn btn-sm btn-primary" @click="emit('goMap')">去配置字段映射并同步 ABox →</button>
    </div>
    <div class="table-wrap">
      <table>
        <thead>
          <tr>
            <th>版本号</th>
            <th>来源</th>
            <th>状态</th>
            <th>当前版本</th>
            <th>发布日期</th>
            <th>更新时间</th>
            <th>操作人</th>
            <th>更新说明</th>
            <th style="width: 210px">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="v in versions" :key="v.id">
            <td class="bold" style="color: var(--text)">{{ v.version }}</td>
            <!-- 来源列：直接展示版本来源类型、数据源名称与勾选表，无需点开改动详情 -->
            <td style="max-width: 260px">
              <span class="tag" :class="v.autoModel ? 'blue' : 'gray'">{{ v.origin || (v.autoModel ? '数据源建模' : '手工创建') }}</span>
              <div v-if="v.autoModel" class="fs12 muted" style="margin-top: 4px; line-height: 1.6">
                <template v-if="v.sourceName || v.sourceTables?.length">
                  {{ v.sourceName || '未记录数据源' }}<template v-if="v.sourceTables?.length"> · 表：{{ v.sourceTables.join('、') }}</template>
                </template>
                <template v-else>未记录来源表</template>
              </div>
            </td>
            <td><span class="tag" :class="v.status === '已发布' ? 'green' : 'yellow'">{{ v.status }}</span></td>
            <td>
              <span v-if="v.is_current" class="tag">当前</span>
              <span v-else class="muted">—</span>
            </td>
            <td>{{ v.release_date || '—' }}</td>
            <td class="fs12 muted" style="white-space: nowrap">{{ v.updated_at || '—' }}</td>
            <td>{{ v.operator || '—' }}</td>
            <td style="max-width: 260px">{{ v.note || '—' }}</td>
            <td>
              <div class="actions">
                <button v-if="autoEnabled && v.autoModel" class="btn btn-xs" :disabled="busy" @click="viewChanges(v)">查看改动</button>
                <button v-if="mayPublish(v)" class="btn btn-xs btn-ghost"
                  :disabled="busy || v.recoveryAction === 'rollback'" @click="publishVersion(v)">{{ v.recoveryAction === 'publish' ? '重试发布' : '发布' }}</button>
                <button v-if="mayRollback(v)" class="btn btn-xs"
                  :disabled="busy || v.recoveryAction === 'publish'" @click="rollbackVersion(v)">{{ v.recoveryAction === 'rollback' ? '重试回滚' : '回滚' }}</button>
              </div>
            </td>
          </tr>
          <tr v-if="!versions.length">
            <td colspan="9"><div class="empty">暂无版本记录</div></td>
          </tr>
        </tbody>
      </table>
    </div>
    <div class="note">命名图约定：urn:ontology:schema 保存当前 Schema，urn:ontology:schema_v{version} 保存历史版本快照，urn:ontology:abox:{tenant} 保存租户实例数据。</div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import ChangeList from './ChangeList.vue'
import { api, type Draft } from './model'
import Modal from '../Modal.vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../../stores/auth'
import { http } from '../../utils/http'

const emit = defineEmits(['goMap'])
const auth = useAuthStore()
const route = useRoute()
const router = useRouter()
const isAdmin = computed(() => auth.user?.roleCode === 'system')
const busy = ref(false)
const publishError = ref('')
const lastPublished = ref('')
const draft = ref<Draft>()
const overview = ref<any>()
const objects = ref<any[]>([])
const versions = ref<any[]>([])
const autoEnabled = computed(() => isAdmin.value && overview.value?.autoModelEnabled === true)
const versionModal = ref(false)
const versionForm = reactive({ version: '', note: '' })

/** 并行加载版本管理需要的概览、对象与版本列表，单项失败不影响其他数据展示。 */
async function loadRefs() {
  const results = await Promise.allSettled([
    http.get('/api/ontology/overview'),
    http.get('/api/ontology/objects'),
    http.get('/api/ontology/versions'),
  ])
  if (results[0].status === 'fulfilled') overview.value = results[0].value || {}
  if (results[1].status === 'fulfilled') objects.value = results[1].value || []
  if (results[2].status === 'fulfilled') versions.value = results[2].value || []
  if (results.some(r => r.status === 'rejected')) ElMessage.error('部分版本数据加载失败，请检查后端服务状态')
}

/** 判断版本是否允许发布（草稿状态、自动建模版本需开启自动建模权限）。 */
function mayPublish(v: any) {
  if (v.recoveryAction) return v.recoveryAction === 'publish' && (!v.autoModel || isAdmin.value)
  return v.status === '草稿' && (!v.autoModel || autoEnabled.value)
}

/** 判断版本是否允许回滚（存在快照、非草稿状态、自动建模版本需开启自动建模权限）。 */
function mayRollback(v: any) {
  if (v.recoveryAction) return v.recoveryAction === 'rollback' && (!v.autoModel || isAdmin.value)
  return v.canRollback === true && v.status !== '草稿' && (!v.autoModel || autoEnabled.value)
}

/** 查看自动建模版本的改动明细（来源、表与对象/属性/关系差异）。 */
async function viewChanges(v: any) {
  busy.value = true
  try {
    draft.value = await http.get(api + '/versions/' + v.id + '/changes')
  } catch (e: any) {
    ElMessage.error(e.message)
  } finally { busy.value = false }
}

/** 从版本改动弹窗回到 AI 从数据源建模并带入 jobId 重新审核。 */
async function reviewAgain() {
  const jobId = draft.value?.jobId
  draft.value = undefined
  await router.replace({ path: '/data-modeling', query: { tab: 'ai', mode: 'source', jobId } })
}

function openVersionModal() {
  versionForm.version = ''
  versionForm.note = ''
  versionModal.value = true
}

/** 新建草稿版本：POST /api/ontology/versions。 */
async function submitVersion() {
  if (!versionForm.version.trim()) {
    ElMessage.warning('请填写版本号')
    return
  }
  busy.value = true
  try {
    await http.post('/api/ontology/versions', { version: versionForm.version.trim(), note: versionForm.note })
    ElMessage.success('版本已创建')
    versionModal.value = false
    await loadRefs()
  } catch (e: any) {
    ElMessage.error(e?.message || '创建失败')
  } finally {
    busy.value = false
  }
}

/** 发布版本：生成模型快照并写入 Fuseki Schema 命名图。 */
async function publishVersion(v: any) {
  try {
    await ElMessageBox.confirm(`确认发布版本「${v.version}」？将生成模型快照并写入 Fuseki Schema 命名图。`, '发布确认', { type: 'warning', confirmButtonText: '确定', cancelButtonText: '取消' })
  } catch {
    return
  }
  busy.value = true
  try {
    publishError.value = ''
    await http.post(`/api/ontology/versions/${v.id}/publish`, {})
    lastPublished.value = v.version
    ElMessage.success(`版本 ${v.version} 已发布`)
    await loadRefs()
  } catch (e: any) {
    publishError.value = `版本 ${v.version} 发布未完成。${e?.message || '请核对实际状态。'}`
    await loadRefs()
  } finally {
    busy.value = false
  }
}

/** 回滚版本：恢复该版本模型快照并重写 Schema。 */
async function rollbackVersion(v: any) {
  try {
    await ElMessageBox.confirm(`确认回滚到版本「${v.version}」？将恢复该版本模型快照并重写 Schema。`, '回滚确认', { type: 'warning', confirmButtonText: '确定', cancelButtonText: '取消' })
  } catch {
    return
  }
  busy.value = true
  try {
    publishError.value = ''
    await http.post(`/api/ontology/versions/${v.id}/rollback`, {})
    ElMessage.success(`已回滚到版本 ${v.version}`)
    await loadRefs()
  } catch (e: any) {
    publishError.value = `版本 ${v.version} 回滚未完成。${e?.message || '请核对实际状态。'}`
    await loadRefs()
  } finally {
    busy.value = false
  }
}

onMounted(loadRefs)
</script>
