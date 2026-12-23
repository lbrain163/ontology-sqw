<template>
  <section v-if="enabled" class="model-settings">
    <div class="row-between wrap">
      <h3>本地 MySQL 数据源 · 本体建模</h3>
      <router-link :to="{path:'/ontology',query:{tab:'ai',mode:'source',sourceId:returnId}}">返回 AI 辅助建模</router-link>
    </div>
    <p>沿用平台连接。启用后，管理员可在授权范围内选表建模。停用后保留连接、本体和历史结果。</p>
    <p v-if="error" role="alert">{{ error }} <button class="btn btn-xs" @click="load">重新检查</button></p>
    <div v-if="sources.length" class="table-wrap">
      <table>
        <thead><tr><th>数据源名称</th><th>本体建模</th><th>授权范围</th><th>连接来源</th><th>操作</th></tr></thead>
        <tbody>
          <tr v-for="s in sources" :key="s.sourceId">
            <td><b>{{ s.name }}</b><code>{{ s.database }}</code></td>
            <td><span class="tag" :class="usable(s) ? 'green' : 'gray'">{{ usable(s) ? '已启用' : unavailable(s) }}</span></td>
            <td>
              <button v-if="s.available && s.tableCount" class="btn btn-ghost btn-sm" :disabled="busy" @click="inspect(s)">
                {{ s.tableCount }} 张表 · {{ s.fieldCount }} 个字段
              </button>
              <span v-else>暂不可选</span>
            </td>
            <td>{{ s.bindingId === 'jdbc' ? '平台连接' : '已关联 NVIDIA 目录' }}</td>
            <td>
              <div class="actions">
                <button class="btn btn-sm" :disabled="busy || (!s.enabled && !s.available)" @click="toggle(s)">{{ s.enabled ? '停用建模' : '启用建模' }}</button>
                <router-link v-if="usable(s) && !busy" class="btn btn-sm btn-primary" :to="{path:'/ontology', query:{tab:'ai', mode:'source', sourceId:s.sourceId}}">去选表</router-link>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else-if="!error">{{ busy ? '正在核对连接…' : '暂无已核准的本地 MySQL 连接。' }}</p>
    <Modal :model-value="!!preview" :title="preview?.name + ' · 授权范围'" @update:model-value="preview = undefined">
      <FieldList v-if="preview" :tables="preview.tables" />
    </Modal>
  </section>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { http } from '../../utils/http'
import FieldList from './FieldList.vue'
import Modal from '../Modal.vue'
import { useAuthStore } from '../../stores/auth'
import { api, usable, unavailable, pendingSelection, type Source, type Catalog } from './model'

const user = useAuthStore().user
const returnId = pendingSelection.get(user)?.sourceId
const sources = ref<Source[]>([])
const enabled = ref(false)
const busy = ref(false)
const error = ref('')
const preview = ref<Catalog & { name: string }>()

async function load() {
  busy.value = true
  error.value = ''
  sources.value = []
  try {
    enabled.value = (await http.get('/api/ontology/overview')).autoModelEnabled === true
    if (enabled.value) sources.value = await http.get(api + '/sources')
  } catch (e) {
    error.value = e.message
  } finally {
    busy.value = false
  }
}
async function toggle(s: Source) {
  if (s.enabled) {
    try {
      await ElMessageBox.confirm(`停用「${s.name}」的建模权限？已选范围将失效，连接、本体和历史结果会保留。`, '停用建模', { type: 'warning', confirmButtonText: '确定', cancelButtonText: '取消' })
    } catch { return }
  }
  busy.value = true
  try {
    const { revision, bindingId } = s
    const result = await http.put<Source>(api + '/sources/' + s.sourceId + '/settings', { enabled: !s.enabled, revision, bindingId })
    if (s.sourceId === returnId) pendingSelection.delete(user)
    ElMessage.success(result.enabled ? '已启用建模，请重新选择业务表' : '已停用建模')
    await load()
  } catch (e) {
    sources.value = []
    error.value = e.message
  } finally {
    busy.value = false
  }
}
async function inspect(s: Source) {
  busy.value = true
  error.value = ''
  try {
    const catalog = await http.get<Catalog>(api + '/sources/' + s.sourceId + '/tables')
    if (catalog.revision !== s.revision) throw new Error('授权范围已变化。')
    preview.value = { ...catalog, name: s.name }
  } catch (e) {
    error.value = e.message
    sources.value = []
  } finally {
    busy.value = false
  }
}
onMounted(load)
</script>
<style scoped>
.model-settings { margin-bottom: 20px; padding: 14px; border-radius: 10px; border: 1px solid var(--line) }
h3 { font-size: 15px }
a { text-decoration: none; font-size: 13px }
a:not(.btn) { color: var(--primary-dark) }
p, code { display: block; font-size: 12px; color: var(--text-2); margin: 6px 0 10px }
code { margin-bottom: 0; overflow-wrap: anywhere }
[role=alert] { color: #a43230 }
.tag { white-space: normal; height: auto; min-height: 22px }
@media(max-width:780px) {
  .model-settings { padding: 0; border: none }
  table, tbody, td { display: block }
  thead { display: none }
  tr { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; border-bottom: 1px solid var(--line); padding: 12px 0 }
  td { padding: 0; border: none }
  td:first-child, td:last-child { width: 100% }
}
</style>
