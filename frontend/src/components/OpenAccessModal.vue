<!--
  对外接入弹窗（P0-02 / T08）
  职责：为单个业务智能体 / 智能应用签发与管理 API Key，并展示外部系统调用示例。
  使用方式：<OpenAccessModal v-model="visible" target-type="agent" :target-id="id" :target-name="name" />
  说明：API Key 明文只在创建成功时返回一次，列表仅展示前缀、状态、调用次数与最近使用时间。
-->
<template>
  <Modal :model-value="modelValue" title="对外接入 · API Key" width="wide" @update:model-value="emit('update:modelValue', $event)">
    <!-- 绑定目标与开放接口地址说明 -->
    <div class="card mb14" style="box-shadow: none; padding: 10px 12px">
      <div class="row wrap" style="gap: 8px">
        <span class="tag blue">绑定目标</span>
        <span class="bold" style="color: var(--text)">{{ targetName || '—' }}</span>
        <span class="fs12 muted">（{{ targetLabel }}）</span>
      </div>
      <div class="fs12 muted" style="margin-top: 6px">
        外部系统调用地址：<span class="mono">POST {{ endpoint }}</span>，请求头携带
        <span class="mono">Authorization: Bearer &lt;API Key&gt;</span> 或 <span class="mono">X-API-Key: &lt;API Key&gt;</span>。
      </div>
    </div>

    <div v-if="targetType === 'agent'" class="mb14 fs12 muted">
      <span class="tag" :class="energyEnabled ? 'green' : 'gray'">能源管家 · {{ energyEnabled === null ? '状态未知' : energyEnabled ? '默认接入已启用' : '默认接入未启用' }}</span>
      运行中的已发布智能体由服务端统一授权，可通过 <span class="mono">GET /open/v1/agents</span> 查询。下方仅管理单独签发的密钥。
    </div>

    <!-- 新建密钥表单：名称 + 有效期 -->
    <div class="row wrap mb14" style="gap: 8px; align-items: flex-end">
      <div class="field" style="margin-bottom: 0; min-width: 200px">
        <label>密钥名称 *</label>
        <input v-model="form.name" class="txt" placeholder="如 外部工单系统" maxlength="64" />
      </div>
      <div class="field" style="margin-bottom: 0; width: 150px">
        <label>有效期（天）</label>
        <input v-model.number="form.expiresInDays" type="number" min="0" max="3650" class="txt" placeholder="0 表示长期" />
      </div>
      <button class="btn btn-primary" :disabled="busy" @click="createKey">{{ busy ? '生成中...' : '生成 API Key' }}</button>
      <button class="btn" :disabled="loading" @click="loadKeys">刷新</button>
    </div>

    <!-- 一次性明文展示区：仅创建成功后出现，提醒用户立即保存 -->
    <div v-if="createdKey" class="mb14" style="padding: 10px 12px; border: 1px solid var(--warning, #F2A93B); border-radius: 8px; background: rgba(242, 169, 59, 0.08)">
      <div class="row-between">
        <span class="bold" style="color: var(--text)">新密钥已生成（明文仅显示这一次，请立即保存）</span>
        <button class="btn btn-xs" @click="copyText(createdKey)">复制密钥</button>
      </div>
      <div class="mono" style="margin-top: 6px; word-break: break-all; color: var(--text)">{{ createdKey }}</div>
    </div>

    <!-- 密钥列表 -->
    <div class="table-wrap mb14">
      <table>
        <thead>
          <tr>
            <th>名称</th>
            <th>密钥前缀</th>
            <th>状态</th>
            <th>调用次数</th>
            <th>最近使用</th>
            <th>过期时间</th>
            <th style="width: 130px">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="k in keys" :key="k.id">
            <td class="bold" style="color: var(--text)">{{ k.name }}</td>
            <td class="mono fs12">{{ k.keyPrefix }}...</td>
            <td>
              <span class="tag" :class="k.enabled ? 'green' : 'gray'">{{ k.enabled ? '已启用' : '已停用' }}</span>
            </td>
            <td class="num">{{ k.callCount ?? 0 }}</td>
            <td class="fs12">{{ k.lastUsedAt || '—' }}</td>
            <td class="fs12">{{ k.expiresAt || '长期有效' }}</td>
            <td>
              <div class="actions">
                <button class="btn btn-xs" @click="toggleKey(k)">{{ k.enabled ? '停用' : '启用' }}</button>
                <button class="btn btn-xs btn-danger" @click="revokeKey(k)">吊销</button>
              </div>
            </td>
          </tr>
          <tr v-if="!keys.length">
            <td colspan="7"><div class="empty">{{ loading ? '加载中...' : '尚未单独签发 API Key' }}</div></td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 调用示例：便于外部系统直接复制联调 -->
    <div class="card" style="box-shadow: none; padding: 10px 12px">
      <div class="row-between" style="margin-bottom: 6px">
        <span class="bold" style="color: var(--text)">调用示例{{ targetType === 'workflow' ? '（事件触发）' : '（SSE 流式）' }}</span>
        <button class="btn btn-xs" @click="copyText(curlExample)">复制示例</button>
      </div>
      <pre class="mono fs12" style="margin: 0; white-space: pre-wrap; word-break: break-all; color: var(--text)">{{ curlExample }}</pre>
    </div>
  </Modal>
</template>

<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from './Modal.vue'
import { http } from '../utils/http'

/**
 * 组件入参：
 * - modelValue：弹窗显隐（v-model）
 * - targetType：绑定目标类型，agent（业务智能体）或 app（智能应用）
 * - targetId：绑定目标 ID
 * - targetName：绑定目标名称（仅用于展示）
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  targetType: { type: String, default: 'agent' },
  targetId: { type: Number, default: 0 },
  targetName: { type: String, default: '' },
  // 工作流事件类型专用：绑定的事件标识（对应 wf_def.event_key）
  targetKey: { type: String, default: '' },
})
/** 声明 v-model 更新事件 */
const emit = defineEmits(['update:modelValue'])

/** 当前目标的密钥列表 */
const keys = ref<any[]>([])
const energyEnabled = ref<boolean | null>(null)
/** 列表加载中标记 */
const loading = ref(false)
/** 创建 / 变更提交中标记 */
const busy = ref(false)
/** 新创建密钥的一次性明文（仅当次弹窗会话内保留） */
const createdKey = ref('')
/** 新建密钥表单 */
const form = reactive({ name: '', expiresInDays: 30 })

/** 绑定目标中文说明 */
const targetLabel = computed(() => {
  if (props.targetType === 'workflow') return `工作流事件 ${props.targetKey || '—'}`
  if (props.targetType === 'app') return `智能应用 #${props.targetId}`
  return `业务智能体 #${props.targetId}`
})

/** 外部系统调用的开放接口路径（页面与后端同源，经前端 Nginx 的 /open/ 反代到后端） */
const endpoint = computed(() => {
  if (props.targetType === 'workflow') return `/open/v1/workflows/${encodeURIComponent(props.targetKey || '')}/trigger`
  return `/open/v1/${props.targetType === 'agent' ? 'agents' : 'apps'}/${props.targetId}/chat`
})

/** 调用示例：优先使用刚生成的明文，否则使用占位符 */
const curlExample = computed(() => {
  const token = createdKey.value || '<YOUR_API_KEY>'
  const body = JSON.stringify({ question: '请介绍你能做什么' })
  const streamFlag = props.targetType === 'workflow' ? '' : '-N '
  return `curl ${streamFlag}-X POST "${location.origin}${endpoint.value}" \\\n  -H "Authorization: Bearer ${token}" \\\n  -H "Content-Type: application/json" \\\n  -d '${body}'`
})

/** 加载当前目标绑定的 API Key 列表 */
async function loadKeys() {
  // 工作流事件用事件标识过滤，agent/app 用目标 ID 过滤
  if (props.targetType === 'workflow' ? !props.targetKey : !props.targetId) return
  loading.value = true
  try {
    if (props.targetType === 'agent') {
      energyEnabled.value = await http.get<{ enabled: boolean }>('/api/open/keys/energy/status')
        .then(status => status.enabled).catch(() => null)
    }
    const params: Record<string, any> = { targetType: props.targetType }
    if (props.targetId > 0) params.targetId = props.targetId
    const list: any[] = (await http.get('/api/open/keys', params)) || []
    // 后端列表接口对 workflow 类型不按 targetKey 过滤，这里在前端按事件标识精确筛选
    keys.value = props.targetType === 'workflow' ? list.filter((k) => k.targetKey === props.targetKey) : list
  } catch (e: any) {
    ElMessage.error(e?.message || '加载 API Key 失败')
  } finally {
    loading.value = false
  }
}

/** 生成新的 API Key：成功后展示一次性明文并刷新列表 */
async function createKey() {
  if (!form.name.trim()) {
    ElMessage.warning('请填写密钥名称')
    return
  }
  if (props.targetType === 'workflow' && !props.targetKey) {
    ElMessage.warning('请先填写并保存事件触发标识')
    return
  }
  busy.value = true
  try {
    const body: Record<string, any> = {
      name: form.name.trim(),
      targetType: props.targetType,
      targetId: props.targetId,
      expiresInDays: Number(form.expiresInDays) || 0,
    }
    if (props.targetType === 'workflow') body.targetKey = props.targetKey
    const res: any = await http.post('/api/open/keys', body)
    createdKey.value = res?.key || ''
    form.name = ''
    ElMessage.success('API Key 已生成，请立即保存明文')
    await loadKeys()
  } catch (e: any) {
    ElMessage.error(e?.message || '生成 API Key 失败')
  } finally {
    busy.value = false
  }
}

/** 启停指定密钥 */
async function toggleKey(k: any) {
  try {
    await http.post(`/api/open/keys/${k.id}/toggle`, {})
    ElMessage.success(k.enabled ? '已停用' : '已启用')
    await loadKeys()
  } catch (e: any) {
    ElMessage.error(e?.message || '操作失败')
  }
}

/** 吊销指定密钥：二次确认后物理删除，立即失效 */
async function revokeKey(k: any) {
  try {
    await ElMessageBox.confirm(`确认吊销 API Key「${k.name}」？吊销后使用该密钥的外部调用会立即失败。`, '吊销确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/open/keys/${k.id}`)
    ElMessage.success('已吊销')
    await loadKeys()
  } catch (e: any) {
    ElMessage.error(e?.message || '吊销失败')
  }
}

/** 复制文本到剪贴板：优先使用 Clipboard API，不可用时提示手动复制 */
async function copyText(text: string) {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('已复制')
  } catch {
    ElMessage.info('当前环境不支持自动复制，请手动选择文本复制')
  }
}

// 每次打开弹窗重置表单与一次性明文，并加载最新密钥列表
watch(
  () => props.modelValue,
  (visible) => {
    if (!visible) return
    createdKey.value = ''
    form.name = ''
    form.expiresInDays = 30
    loadKeys()
  },
)
</script>
