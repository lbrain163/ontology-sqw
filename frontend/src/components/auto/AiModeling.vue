<template>
  <!-- AI 辅助建模：支持按业务描述建模与从数据源建模（NVIDIA Auto Ontology），从本体建模页独立到「数据建模与 ABox」菜单 -->
  <div class="ao">
    <!-- 建模方式切换：仅系统管理员且后端开启自动建模时显示 -->
    <div v-if="autoEnabled" class="grid g2 mb14 ao" role="group" aria-label="建模方式">
      <button class="choice" :aria-pressed="!bySource" @click="bySource = false">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><path d="M13 5H5a2 2 0 0 0-2 2v12a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-8M17 3l4 4-10 10-5 1 1-5z" /></svg>
        <span class="grow"><b>按业务描述建模</b><small>写下业务需求，生成对象、关系和规则建议</small></span>
        <span class="radio"></span>
      </button>
      <button class="choice" :aria-pressed="bySource" @click="bySource = true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"><ellipse cx="12" cy="5" rx="8" ry="3" /><path d="M4 5v14c0 4 16 4 16 0V5M4 12c0 4 16 4 16 0" /></svg>
        <span class="grow"><b>从数据源建模</b><span class="vendor">NVIDIA Auto Ontology</span><small>勾选业务表，从表结构中识别对象和关联</small></span>
        <span class="radio"></span>
      </button>
    </div>

    <!-- 从数据源建模：首次切换时懒加载 SourceModel，查询参数 jobId/sourceId 由组件内部处理 -->
    <div v-if="autoEnabled && sourceOpened" v-show="bySource">
      <SourceModel :key="reviewSequence" :objects="objects" :relations="relations" :versions="versions" @saved="emit('saved')" />
    </div>

    <!-- 按业务描述建模：左侧输入业务描述由 LLM 生成建议，右侧预览建议对象/关系/规则并支持一键应用 -->
    <template v-if="!autoEnabled || !bySource">
      <div class="grid g2">
        <div class="card" style="box-shadow: none">
          <div class="card-title">AI 辅助本体建模<span class="sub">由 LLM 依据业务描述生成对象、关系与规则建议</span></div>
          <div class="field">
            <label>业务描述 *</label>
            <textarea
              v-model="aiDescription"
              class="txt"
              rows="7"
              placeholder="例如：我们计划新增「换电站」业务，包含换电站、电池包、换电订单三类对象；换电站挂载于站点，电池包归属换电站，换电订单关联车辆与电池包，需要约束订单状态与电池健康度。"
            ></textarea>
          </div>
          <div class="row mt12">
            <button class="btn btn-primary" :disabled="aiLoading" @click="runAiSuggest">{{ aiLoading ? '生成中...' : '✦ 生成建模建议' }}</button>
            <button class="btn" @click="aiDescription = ''">清空</button>
          </div>
          <div class="note">
            建议结果会参考当前已有对象（{{ objects.length }} 个）与关系（{{ relations.length }} 条），应用时自动跳过已存在的对象与同名关系。若未配置 LLM API Key，ai-service 将返回 60001 错误。
          </div>
        </div>
        <div class="card" style="box-shadow: none">
          <div class="card-title">
            <span>建议预览</span>
            <button v-if="aiResult" class="btn btn-sm btn-primary" :disabled="busy" @click="applyAi">应用全部建议</button>
          </div>
          <template v-if="aiResult">
            <div v-if="aiResult.summary || aiResult.reasoning" class="note" style="margin-top: 0; margin-bottom: 10px; color: var(--text-2)">{{ aiResult.summary || aiResult.reasoning }}</div>
            <div class="mini-title">建议对象（{{ (aiResult.objects || []).length }}）</div>
            <div v-if="(aiResult.objects || []).length" class="mb12">
              <div v-for="o in aiResult.objects" :key="o.code || o.id" class="list-row">
                <span class="tag">{{ o.code || o.id }}</span>
                <div class="grow">
                  <div class="bold">{{ o.name || o.cn }}</div>
                  <div class="fs12 muted">父类：{{ o.parent || '—' }} · 属性 {{ (o.attributes || o.attrs || []).length }} 个 · {{ o.desc || o.description || '' }}</div>
                </div>
              </div>
            </div>
            <div class="mini-title">建议关系（{{ (aiResult.relations || []).length }}）</div>
            <div v-if="(aiResult.relations || []).length" class="mb12">
              <div v-for="r in aiResult.relations" :key="r.name || r.id" class="list-row">
                <span class="tag yellow">{{ r.name || r.id }}</span>
                <div class="grow">
                  <div>{{ r.subject || r.subjectType }} <span class="muted">→</span> {{ r.object || r.objectType }}</div>
                  <div class="fs12 muted">{{ r.desc || r.description || '' }}</div>
                </div>
              </div>
            </div>
            <div class="mini-title">建议规则（{{ (aiResult.rules || []).length }}）</div>
            <div v-if="(aiResult.rules || []).length">
              <div v-for="(r, i) in aiResult.rules" :key="i" class="list-row">
                <span class="tag red">{{ r.level || 'warn' }}</span>
                <div class="grow">
                  <div class="bold">{{ r.name }}</div>
                  <div class="fs12 muted mono">{{ r.expr || r.expression }}</div>
                </div>
              </div>
            </div>
          </template>
          <div v-else class="empty" style="padding: 50px 10px">填写左侧业务描述并生成建议后，将在此展示可应用的对象、关系与规则</div>
        </div>
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import SourceModel from './SourceModel.vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useAuthStore } from '../../stores/auth'
import { http } from '../../utils/http'

const emit = defineEmits(['saved'])
const auth = useAuthStore()
const route = useRoute()
const isAdmin = computed(() => auth.user?.roleCode === 'system')

/** 从本体概览加载自动建模开关，用于决定是否展示「从数据源建模」入口 */
const overview = ref<any>()
const autoEnabled = computed(() => isAdmin.value && overview.value?.autoModelEnabled === true)

/** 建模方式：true=从数据源建模，false=按业务描述建模；支持通过 ?mode=source 直接打开数据源建模 */
const bySource = ref(route.query.mode === 'source')
const sourceOpened = ref(bySource.value)
watch(bySource, value => { if (value) sourceOpened.value = true })
const reviewSequence = ref(0)

/** 本体对象、关系与版本列表，用于 AI 建议预览提示及数据源建模审核（复用本体建模接口） */
const objects = ref<any[]>([])
const relations = ref<any[]>([])
const versions = ref<any[]>([])

/** 按业务描述建模的输入、生成状态与建议结果 */
const aiDescription = ref('')
const aiLoading = ref(false)
const aiResult = ref<any>(null)
const busy = ref(false)

/**
 * 加载本体引用数据（概览、对象、关系、版本）。
 * 单项失败不阻塞其他数据展示，供两种建模方式共享。
 */
async function loadRefs() {
  const results = await Promise.allSettled([
    http.get('/api/ontology/overview'),
    http.get('/api/ontology/objects'),
    http.get('/api/ontology/relations'),
    http.get('/api/ontology/versions'),
  ])
  if (results[0].status === 'fulfilled') overview.value = results[0].value || {}
  if (results[1].status === 'fulfilled') objects.value = results[1].value || []
  if (results[2].status === 'fulfilled') relations.value = results[2].value || []
  if (results[3].status === 'fulfilled') versions.value = results[3].value || []
}

/**
 * 请求 AI 生成建模建议：POST /api/ontology/ai/suggest。
 * 未配置 LLM Key 时后端返回 60001，这里清空结果并提示错误信息。
 */
async function runAiSuggest() {
  if (!aiDescription.value.trim()) {
    ElMessage.warning('请填写业务描述')
    return
  }
  aiLoading.value = true
  try {
    aiResult.value = await http.post('/api/ontology/ai/suggest', { description: aiDescription.value.trim() })
    ElMessage.success('建模建议生成完成')
  } catch (e: any) {
    aiResult.value = null
    ElMessage.error(e?.message || 'AI 建模建议生成失败')
  } finally {
    aiLoading.value = false
  }
}

/**
 * 应用 AI 建议：确认后 POST /api/ontology/ai/apply 写入对象/关系/规则。
 * 后端自动跳过已存在项；成功后刷新引用数据，便于继续审核或切到从数据源建模。
 */
async function applyAi() {
  if (!aiResult.value) return
  try {
    await ElMessageBox.confirm('确认将预览中的对象、关系与规则建议写入本体模型？已存在的对象与同名关系将自动跳过。', '应用确认', { type: 'warning' })
  } catch {
    return
  }
  busy.value = true
  try {
    const res = await http.post('/api/ontology/ai/apply', {
      objects: aiResult.value.objects || [],
      relations: aiResult.value.relations || [],
      rules: aiResult.value.rules || [],
    })
    ElMessage.success(`已应用建议：新增对象 ${res?.objectsAdded ?? 0} 个、关系 ${res?.relationsAdded ?? 0} 条、规则 ${res?.rulesAdded ?? 0} 条`)
    aiResult.value = null
    await loadRefs()
  } catch (e: any) {
    ElMessage.error(e?.message || '应用失败')
  } finally {
    busy.value = false
  }
}

onMounted(loadRefs)
</script>
