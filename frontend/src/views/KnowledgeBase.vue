<template>
  <!-- 知识库页：知识空间卡片 + 文档管理（上传/预览/重索引/编辑/删除/批量操作）+ 召回测试 -->
  <div class="page">
    <!-- 页头：标题说明、刷新按钮（loadAll）、召回测试入口与新建知识库入口 -->
    <div class="page-head">
      <div>
        <div class="page-title">知识库</div>
        <div class="page-desc">按业务空间管理设备手册、运维规程和技术标准。文档完成向量索引后，可在智能问答中检索并查看来源。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
        <button class="btn btn-sm" :disabled="!statsReady" @click="openRecallModal">召回测试</button>
        <button class="btn btn-sm btn-primary" :disabled="!statsReady" @click="openSpaceModal()">＋ 新建知识库</button>
      </div>
    </div>

    <!-- 知识库 KPI 区：空间数、文档数、切片数、向量模型 -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">知识库空间</div>
        <div class="kpi-value num">{{ stats.spaces ?? spaces.length }}<small>个</small></div>
        <div class="kpi-foot">按业务域隔离管理</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">知识文档</div>
        <div class="kpi-value num">{{ stats.docs ?? '—' }}<small>份</small></div>
        <div class="kpi-foot">支持 TXT / MD / PDF / DOCX 等</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">知识切片</div>
        <div class="kpi-value num">{{ stats.chunks ?? '—' }}<small>片</small></div>
        <div class="kpi-foot">已向量化 {{ stats.vectorChunks ?? '—' }} 片</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">向量模型</div>
        <div class="kpi-value" style="font-size: 17px; padding-top: 6px">{{ stats.embeddingModel || '—' }}</div>
        <div class="kpi-foot">pgvector 余弦相似度召回</div>
      </div>
    </div>

    <!-- 知识空间卡片区：点击切换当前空间（selectSpace），卡片内支持编辑与删除 -->
    <div class="grid g4 mb14">
      <div
        v-for="s in spaces"
        :key="s.id"
        class="space-card"
        :class="{ active: activeSpace && activeSpace.id === s.id }"
        @click="selectSpace(s)"
      >
        <div class="row-between">
          <div class="row" style="min-width: 0">
            <span class="space-dot" :style="{ backgroundColor: s.color || '#7C5CFC' }"></span>
            <span class="bold ellipsis" style="color: var(--text)">{{ s.name }}</span>
          </div>
          <div class="row" @click.stop>
            <button class="btn btn-xs" @click="openSpaceModal(s)">编辑</button>
            <button class="btn btn-xs btn-danger" @click="removeSpace(s)">删</button>
          </div>
        </div>
        <div class="fs12 muted mt8 ellipsis" :title="s.desc">{{ s.desc || '暂无描述' }}</div>
        <div class="row-between mt8 fs12">
          <span class="text-2">{{ s.docsCount }} 份文档 · {{ s.chunksCount }} 切片</span>
          <span class="tag gray">TopK {{ s.cfg?.topK }} · 阈值 {{ s.cfg?.threshold }}</span>
        </div>
      </div>
    </div>

    <!-- 文档管理区：当前空间下的文档列表，含批量发布/删除、上传入口、筛选栏与文档表格 -->
    <div class="card">
      <div class="row-between mb12">
        <div class="card-title" style="margin-bottom: 0">
          <span>{{ activeSpace ? activeSpace.name : '文档列表' }}</span>
          <span class="sub">向量模型 {{ activeSpace?.cfg?.model || stats.embeddingModel || '—' }} · 重排 {{ activeSpace?.cfg?.rerank || '开启' }}</span>
        </div>
        <!-- 批量操作与上传按钮：勾选文档后可批量发布/删除，需先选中空间才能上传 -->
        <div class="row">
          <button class="btn btn-sm" :disabled="!selectedIds.length" @click="batchAction('publish')">批量发布（{{ selectedIds.length }}）</button>
          <button class="btn btn-sm btn-danger" :disabled="!selectedIds.length" @click="batchAction('delete')">批量删除</button>
          <button class="btn btn-sm btn-primary" :disabled="!activeSpace || !statsReady" @click="openUploadModal">＋ 上传知识文件</button>
        </div>
      </div>

      <!-- 文档筛选栏：按分类、状态筛选（变化即查询）与关键词回车查询 -->
      <div class="filter-bar">
        <label>分类</label>
        <select v-model="filters.cat" style="width: 130px" @change="loadDocs">
          <option value="all">全部分类</option>
          <option v-for="c in categories" :key="c" :value="c">{{ c }}</option>
        </select>
        <label>状态</label>
        <select v-model="filters.status" style="width: 130px" @change="loadDocs">
          <option value="all">全部状态</option>
          <option value="处理中">处理中</option>
          <option v-if="stats.managedQa" value="待复核">待复核</option>
          <option value="已索引">已索引</option>
          <option value="已发布">已发布</option>
          <option value="索引失败">索引失败</option>
          <option value="解析失败">解析失败</option>
        </select>
        <input v-model="filters.keyword" class="txt w220" placeholder="搜索文档名称 / 描述" @keydown.enter="loadDocs" />
        <button class="btn btn-sm" @click="loadDocs">查询</button>
        <button class="btn btn-sm" @click="resetFilters">重置</button>
      </div>

      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th style="width: 36px">
                <input type="checkbox" class="checkbox" :checked="allChecked" @change="toggleAll" />
              </th>
              <th>文档名称</th>
              <th>分类</th>
              <th>版本</th>
              <th>状态</th>
              <th>切片数</th>
              <th>大小</th>
              <th>更新时间</th>
              <th style="width: 230px">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="d in docs" :key="d.id" :class="{ selected: selectedIds.includes(d.id) }">
              <td><input type="checkbox" class="checkbox" :checked="selectedIds.includes(d.id)" @change="toggleSelect(d.id)" /></td>
              <td style="max-width: 280px">
                <div class="bold" style="color: var(--text)">{{ d.name }}</div>
                <div class="fs12 muted ellipsis" :title="d.desc">{{ d.desc || '—' }}</div>
                <div v-if="d.errorMsg" class="fs12" style="color: var(--red); white-space: normal">{{ d.errorMsg }}</div>
              </td>
              <td><span class="tag blue">{{ d.cat }}</span></td>
              <td>{{ d.version || '—' }}</td>
              <td>
                <span v-if="d.hasOriginal === false" class="tag gray">未上传原件</span>
                <span v-else class="tag" :class="statusClass(d.status)">{{ d.status }}</span>
              </td>
              <td class="num">{{ d.chunks ?? 0 }}</td>
              <td>{{ d.size || '—' }}</td>
              <td class="fs12">{{ d.updated || '—' }}</td>
              <td>
                <div class="actions">
                  <button class="btn btn-xs btn-ghost" @click="openPreview(d)">预览</button>
                  <button class="btn btn-xs" :disabled="!statsReady || reindexingId === d.id || d.hasOriginal === false" @click="reindex(d)">{{ reindexingId === d.id ? '索引中...' : '重索引' }}</button>
                  <button class="btn btn-xs" @click="openEditDoc(d)">编辑</button>
                  <button class="btn btn-xs btn-danger" @click="removeDoc(d)">删除</button>
                </div>
              </td>
            </tr>
            <tr v-if="!docs.length">
              <td colspan="9"><div class="empty">{{ docsLoading ? '加载中...' : '当前空间暂无匹配的知识文档' }}</div></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div class="note" v-if="stats.managedQa">未上传原件的演示记录无法检索。上传文件后，只有已复核的公开文档会提交给硅基流动进行向量化。</div>
      <div class="note" v-else>上传后，系统将原件存入 MinIO，由 Tika 提取文本并切片，再将向量写入 pgvector。可在文档预览中查看索引结果。</div>
    </div>

    <!-- 上传知识文件弹窗：选择文件并填写元信息，提交后调用 submitUpload 以 FormData 上传并触发解析索引 -->
    <Modal v-model="uploadModal" title="上传知识文件" width="wide">
      <div class="form-grid">
        <div class="field full">
          <label>选择文件 *</label>
          <input ref="fileInput" type="file" accept=".txt,.md,.markdown,.pdf,.doc,.docx,.csv,.json,.html,.htm" @change="onFileChange" />
          <span class="hint">支持 TXT / Markdown / PDF / Word / CSV / JSON / HTML，最大 50MB。</span>
          <template v-if="stats.managedQa">
            <span class="hint">仅上传公开示例。已复核样例自动交由硅基流动向量化，命中片段会发送给 MiniMax。其他文件默认仅在本地解析。</span>
            <label v-if="stats.canApproveManaged">
              <input v-model="uploadForm.managedApproved" type="checkbox" :disabled="!uploadForm.file" />
              我已确认文件可公开，同意交由硅基流动向量化并用于 MiniMax 问答。
            </label>
          </template>
        </div>
        <div class="field">
          <label>文档名称 *</label>
          <input v-model="uploadForm.name" class="txt" placeholder="如 储能系统运维规程" />
        </div>
        <div class="field">
          <label>业务分类</label>
          <select v-model="uploadForm.cat">
            <option v-for="c in categories" :key="c" :value="c">{{ c }}</option>
          </select>
        </div>
        <div class="field">
          <label>版本号</label>
          <input v-model="uploadForm.version" class="txt" placeholder="V1.0" />
        </div>
        <div class="field">
          <label>关联对象（可选）</label>
          <input v-model="uploadForm.objectName" class="txt" placeholder="如 Device / EnergyStorage" />
        </div>
        <div class="field full">
          <label>文档说明</label>
          <textarea v-model="uploadForm.desc" class="txt" rows="2" placeholder="文档内容摘要与适用场景"></textarea>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="uploadModal = false">取消</button>
        <button class="btn btn-primary" :disabled="uploading" @click="submitUpload">{{ uploading ? '上传中...' : stats.managedQa ? '上传' : '上传并索引' }}</button>
      </template>
    </Modal>

    <!-- 文档切片预览弹窗：展示文档元信息与前 20 个切片的文本内容 -->
    <Modal v-model="previewModal" :title="previewData?.doc?.name || '文档切片预览'" width="xwide">
      <template v-if="previewData">
        <div class="row wrap mb12">
          <span class="tag blue">{{ previewData.doc.cat }}</span>
          <span class="tag">{{ previewData.doc.version }}</span>
          <span v-if="previewData.doc.hasOriginal === false" class="tag gray">未上传原件</span>
          <span v-else class="tag" :class="statusClass(previewData.doc.status)">{{ previewData.doc.status }}</span>
          <span class="muted fs12">共 {{ previewData.doc.chunks }} 个切片（最多展示前 20 个） · 大小 {{ previewData.doc.size }} · 更新于 {{ previewData.doc.updated }}</span>
        </div>
        <div class="note" style="margin-top: 0; margin-bottom: 12px">{{ previewData.doc.desc || '暂无文档说明' }}</div>
        <div v-if="previewData.doc.errorMsg" class="mb12 fs13" style="color: var(--red)">错误信息：{{ previewData.doc.errorMsg }}</div>
        <div v-if="!previewData.chunks.length" class="empty">
          {{ previewData.doc.hasOriginal === false ? '未上传原件，请先上传文档。' : '暂无切片内容' }}
        </div>
        <div v-for="c in previewData.chunks" :key="c.index" class="card mb12" style="box-shadow: none; background: #fbfaff">
          <div class="row-between mb12" style="margin-bottom: 6px">
            <span class="tag">切片 #{{ c.index }}</span>
            <span class="muted fs12">{{ c.charCount }} 字</span>
          </div>
          <div class="fs13" style="line-height: 1.8; white-space: pre-wrap; color: var(--text-2)">{{ c.content }}</div>
        </div>
      </template>
      <div v-else class="loading-line">加载中...</div>
    </Modal>

    <!-- 编辑文档弹窗：修改文档元信息与状态，提交调用 submitEditDoc -->
    <Modal v-model="editDocModal" title="编辑知识文件" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>文档名称 *</label>
          <input v-model="editDocForm.name" class="txt" />
        </div>
        <div class="field">
          <label>业务分类</label>
          <select v-model="editDocForm.cat">
            <option v-for="c in categories" :key="c" :value="c">{{ c }}</option>
          </select>
        </div>
        <div class="field">
          <label>版本号</label>
          <input v-model="editDocForm.version" class="txt" />
        </div>
        <div class="field">
          <label>状态</label>
          <select v-model="editDocForm.status">
            <option value="处理中">处理中</option>
            <option v-if="stats.managedQa" value="待复核">待复核</option>
            <option value="已索引">已索引</option>
            <option value="已发布">已发布</option>
            <option value="索引失败">索引失败</option>
            <option value="解析失败">解析失败</option>
          </select>
        </div>
        <div class="field">
          <label>关联对象</label>
          <input v-model="editDocForm.objectName" class="txt" />
        </div>
        <div class="field full">
          <label>文档说明</label>
          <textarea v-model="editDocForm.desc" class="txt" rows="2"></textarea>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="editDocModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitEditDoc">保存</button>
      </template>
    </Modal>

    <!-- 知识召回测试弹窗：输入测试问题调用 /api/kb/recall，展示命中的知识片段与相似度 -->
    <Modal v-model="recallModal" title="知识召回测试" width="xwide">
      <p v-if="stats.managedQa" class="note">请勿输入敏感信息，将使用硅基流动进行检索。</p>
      <div class="form-grid">
        <div class="field full">
          <label>测试问题 *</label>
          <textarea v-model="recallForm.query" class="txt" rows="2" placeholder="例如：储能系统电池簇巡检周期与告警处置要求是什么？"></textarea>
        </div>
        <div class="field">
          <label>检索空间</label>
          <select v-model="recallForm.spaceId">
            <option value="">全部空间</option>
            <option v-for="s in spaces" :key="s.id" :value="String(s.id)">{{ s.name }}</option>
          </select>
        </div>
        <div class="field">
          <label>TopK / 阈值（可选，{{ stats.managedQa ? '默认阈值 0.35' : '默认取空间配置' }}）</label>
          <div class="row">
            <input v-model="recallForm.topK" class="txt" style="width: 80px" placeholder="TopK" />
            <input v-model="recallForm.threshold" class="txt" style="width: 110px" :placeholder="stats.managedQa ? '阈值 0.35' : '阈值如 0.3'" />
          </div>
        </div>
      </div>
      <div class="row mt12">
        <button class="btn btn-primary" :disabled="recallLoading" @click="runRecall">{{ recallLoading ? '召回中...' : '执行召回' }}</button>
        <span v-if="recallResult" class="fs12 muted">{{ recallResult.message }} · 实际 topK={{ recallResult.topK }} · 阈值={{ recallResult.threshold }}</span>
      </div>
      <div v-if="recallResult" class="mt12">
        <div v-if="recallResult.hits?.length">
          <div v-for="(h, i) in recallResult.hits" :key="i" class="card mb12" style="box-shadow: none; background: #fbfaff">
            <div class="row-between" style="margin-bottom: 6px">
              <div class="row">
                <span class="tag">#{{ i + 1 }}</span>
                <span class="bold fs13">{{ h.docName }}</span>
                <span class="tag blue">{{ h.category }}</span>
                <span class="muted fs12">切片 #{{ h.chunkIndex + 1 }}</span>
              </div>
              <span class="tag" :class="h.score >= 0.75 ? 'green' : h.score >= 0.5 ? 'yellow' : 'gray'">相似度 {{ Number(h.score || 0).toFixed(4) }}</span>
            </div>
            <div class="fs13" style="line-height: 1.75; color: var(--text-2); white-space: pre-wrap">{{ h.content }}</div>
          </div>
        </div>
        <div v-else class="empty">{{ recallResult.message }}</div>
      </div>
    </Modal>

    <!-- 知识库空间新增/编辑弹窗：配置名称、主题色、TopK、阈值、向量模型与重排，提交调用 submitSpace -->
    <Modal v-model="spaceModal" :title="spaceForm.id ? '编辑知识库' : '新建知识库'" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>知识库名称 *</label>
          <input v-model="spaceForm.name" class="txt" placeholder="如 设备运维知识库" />
        </div>
        <div class="field">
          <label>主题色</label>
          <select v-model="spaceForm.color">
            <option v-for="c in colorOptions" :key="c" :value="c">{{ c }}</option>
          </select>
        </div>
        <div class="field full">
          <label>描述</label>
          <input v-model="spaceForm.desc" class="txt" placeholder="知识库覆盖范围说明" />
        </div>
        <div class="field">
          <label>TopK</label>
          <input v-model="spaceForm.topK" class="txt" placeholder="5" />
        </div>
        <div class="field">
          <label>相似度阈值</label>
          <input v-model="spaceForm.threshold" class="txt" :placeholder="String(defaultThreshold)" />
        </div>
        <div class="field">
          <label>向量模型</label>
          <input v-model="spaceForm.model" class="txt" placeholder="留空使用系统默认" />
        </div>
        <div class="field">
          <label>重排</label>
          <select v-model="spaceForm.rerank">
            <option value="开启">开启</option>
            <option value="关闭">关闭</option>
          </select>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="spaceModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitSpace">保存</button>
      </template>
    </Modal>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'

/** 页面数据加载中标记 */
const loading = ref(false)
/** 弹窗表单提交中标记 */
const busy = ref(false)
/** 文档列表加载中标记 */
const docsLoading = ref(false)
/** 上传并索引进行中标记 */
const uploading = ref(false)
/** 正在重索引的文档 ID（用于禁用对应行的重索引按钮并显示进度文案） */
const reindexingId = ref<number | null>(null)

/** 知识空间列表（GET /api/kb/spaces） */
const spaces = ref<any[]>([])
/** 当前选中的知识空间 */
const activeSpace = ref<any>(null)
/** 当前空间下的文档列表（GET /api/kb/spaces/:id/docs） */
const docs = ref<any[]>([])
/** 知识库统计数据（GET /api/kb/stats 返回：spaces、docs、chunks、embeddingModel） */
const stats = ref<any>({})
const statsReady = ref(false)
/** 表格中勾选的文档 ID 集合（用于批量发布/删除） */
const selectedIds = ref<number[]>([])

/** 文档筛选条件：分类（all=全部）、状态（all=全部）、关键词 */
const filters = reactive({ cat: 'all', status: 'all', keyword: '' })
/** 业务分类可选项 */
const categories = ['设备手册', '运维规程', '技术标准', '故障案例', '政策文件', '项目资料']
/** 知识空间主题色可选项 */
const colorOptions = ['#7C5CFC', '#2E7CF6', '#22A06B', '#F2A93B', '#0EA5A5', '#E5484D']

/** 当前列表是否已全选：列表非空且所有文档 ID 都在 selectedIds 中 */
const allChecked = computed(() => docs.value.length > 0 && docs.value.every((d) => selectedIds.value.includes(d.id)))

/** 文档状态映射为标签样式类名：已索引/已发布绿、处理中蓝、失败红、其他灰 */
function statusClass(s: string) {
  if (s === '已索引' || s === '已发布') return 'green'
  if (s === '处理中') return 'blue'
  if (s === '索引失败' || s === '解析失败') return 'red'
  return 'gray'
}

/**
 * 加载知识空间列表（GET /api/kb/spaces）。
 * 若当前已有选中空间，则在最新列表中定位同名记录以刷新统计（找不到则回退首项或 null）；
 * 否则默认选中第一个空间。
 */
async function loadSpaces() {
  spaces.value = (await http.get('/api/kb/spaces')) || []
  if (activeSpace.value) {
    const found = spaces.value.find((s) => s.id === activeSpace.value.id)
    activeSpace.value = found || spaces.value[0] || null
  } else {
    activeSpace.value = spaces.value[0] || null
  }
}

/**
 * 加载当前知识空间下的文档列表。
 * 无选中空间时清空列表；有空间时携带分类/状态/关键词筛选参数调用
 * GET /api/kb/spaces/:id/docs，并剔除已不在当前列表中的勾选项；
 * 失败时提示「文档加载失败」，finally 复位 docsLoading。
 */
async function loadDocs() {
  if (!activeSpace.value) {
    docs.value = []
    return
  }
  docsLoading.value = true
  try {
    docs.value =
      (await http.get(`/api/kb/spaces/${activeSpace.value.id}/docs`, {
        cat: filters.cat,
        status: filters.status,
        keyword: filters.keyword.trim(),
      })) || []
    selectedIds.value = selectedIds.value.filter((id) => docs.value.some((d) => d.id === id))
  } catch (e: any) {
    ElMessage.error(e?.message || '文档加载失败')
  } finally {
    docsLoading.value = false
  }
}

/**
 * 加载知识库统计数据（GET /api/kb/stats）。
 */
async function loadStats() {
  stats.value = (await http.get('/api/kb/stats')) || {}
  statsReady.value = true
}

/**
 * 加载知识库页面全部数据。
 * 先加载空间列表确定当前空间，再并发加载该空间的文档与全局统计；失败时提示「知识库加载失败」。
 */
async function loadAll() {
  loading.value = true
  try {
    await loadSpaces()
    await Promise.all([loadDocs(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || '知识库加载失败')
  } finally {
    loading.value = false
  }
}

/**
 * 切换当前知识空间。
 * 点击同一空间不处理；切换后清空勾选与筛选条件并重新加载该空间文档。
 * @param s 目标知识空间
 */
function selectSpace(s: any) {
  if (activeSpace.value?.id === s.id) return
  activeSpace.value = s
  selectedIds.value = []
  filters.cat = 'all'
  filters.status = 'all'
  filters.keyword = ''
  loadDocs()
}

/**
 * 重置文档筛选条件为默认值并重新查询。
 */
function resetFilters() {
  filters.cat = 'all'
  filters.status = 'all'
  filters.keyword = ''
  loadDocs()
}

/**
 * 切换单个文档的勾选状态。
 * @param id 文档 ID
 */
function toggleSelect(id: number) {
  if (selectedIds.value.includes(id)) selectedIds.value = selectedIds.value.filter((x) => x !== id)
  else selectedIds.value = [...selectedIds.value, id]
}
/**
 * 全选 / 取消全选当前文档列表。
 */
function toggleAll() {
  if (allChecked.value) selectedIds.value = []
  else selectedIds.value = docs.value.map((d) => d.id)
}

// 上传
/** 上传文档弹窗显隐状态 */
const uploadModal = ref(false)
/** 文件输入框 DOM 引用（用于重置已选文件） */
const fileInput = ref<HTMLInputElement | null>(null)
/** 上传表单数据：文件、文档名称、分类、版本、说明、关联对象 */
const uploadForm = reactive<any>({ file: null as File | null, name: '', cat: '设备手册', version: 'V1.0', desc: '', objectName: '', managedApproved: false })

/**
 * 打开上传弹窗：重置表单为默认值并清空文件输入框。
 */
function openUploadModal() {
  Object.assign(uploadForm, { file: null, name: '', cat: '设备手册', version: 'V1.0', desc: '', objectName: '', managedApproved: false })
  if (fileInput.value) fileInput.value.value = ''
  uploadModal.value = true
}

/**
 * 文件选择变化处理：记录选中的文件；若文档名称尚未填写，则用去掉扩展名的文件名自动填充。
 * @param e 文件输入框 change 事件
 */
function onFileChange(e: Event) {
  const input = e.target as HTMLInputElement
  const f = input.files && input.files[0] ? input.files[0] : null
  uploadForm.file = f
  uploadForm.managedApproved = false
  if (f) {
    const base = f.name.replace(/\.[^.]+$/, '')
    if (!uploadForm.name) uploadForm.name = base
  }
}

/**
 * 提交文档上传。
 * 校验已选中空间、已选择文件、文档名称非空 → 构造 FormData（file/name/cat/version/desc/objectName）
 * → 调用 http.upload POST /api/kb/spaces/:id/docs（后端执行 MinIO 存储、Tika 解析、切片与向量索引）；
 * 根据返回的 status 区分成功（已索引，提示切片数）与部分成功（非已索引，提示失败原因与排查建议）；
 * 成功后关闭弹窗并刷新文档、空间与统计；失败提示「上传失败」。
 */
async function submitUpload() {
  if (!activeSpace.value) return
  if (!uploadForm.file) {
    ElMessage.warning('请选择要上传的文件')
    return
  }
  if (!uploadForm.name.trim()) {
    ElMessage.warning('请填写文档名称')
    return
  }
  uploading.value = true
  try {
    const fd = new FormData()
    fd.append('file', uploadForm.file)
    if (stats.value.canApproveManaged && uploadForm.managedApproved) fd.append('managedApproved', 'true')
    fd.append('name', uploadForm.name.trim())
    fd.append('cat', uploadForm.cat)
    fd.append('version', uploadForm.version || 'V1.0')
    fd.append('desc', uploadForm.desc || '')
    fd.append('objectName', uploadForm.objectName || '')
    const res = await http.upload(`/api/kb/spaces/${activeSpace.value.id}/docs`, fd)
    if (res?.status === '已索引') {
      ElMessage.success(`上传成功，已生成 ${res.chunks ?? 0} 个切片并完成向量索引`)
    } else {
      ElMessage.warning(`上传完成，但索引状态为「${res?.status}」：${res?.errorMsg || '请检查 Embedding 配置或 Tika 服务'}`)
    }
    uploadModal.value = false
    await Promise.all([loadDocs(), loadSpaces(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || '上传失败')
  } finally {
    uploading.value = false
  }
}

// 预览
/** 文档预览弹窗显隐状态 */
const previewModal = ref(false)
/** 预览数据（GET /api/kb/docs/:id/preview 返回：doc 文档信息、chunks 切片列表） */
const previewData = ref<any>(null)

/**
 * 打开文档预览弹窗并加载切片数据。
 * 先打开弹窗显示加载态，再请求 GET /api/kb/docs/:id/preview；失败时提示并关闭弹窗。
 * @param d 文档记录
 */
async function openPreview(d: any) {
  previewModal.value = true
  previewData.value = null
  try {
    previewData.value = await http.get(`/api/kb/docs/${d.id}/preview`)
  } catch (e: any) {
    ElMessage.error(e?.message || '预览加载失败')
    previewModal.value = false
  }
}

/**
 * 重新索引文档。
 * 调用 POST /api/kb/docs/:id/reindex 重新执行解析切片与向量化；
 * 根据返回 status 提示成功（含切片数）或异常状态，随后刷新文档、空间与统计。
 * @param d 文档记录
 */
async function reindex(d: any) {
  const approve = !!stats.value.canApproveManaged
  if (approve) {
    try {
      await ElMessageBox.confirm(
        `请确认「${d.name}」可以公开，同意交由硅基流动向量化并用于 MiniMax 问答。`,
        '确认云端向量化', { confirmButtonText: '同意并重索引', type: 'warning' }
      )
    } catch { return }
  }
  reindexingId.value = d.id
  try {
    const res = await http.post(`/api/kb/docs/${d.id}/reindex${approve ? '?managedApproved=true' : ''}`, {})
    if (res?.status === '已索引') ElMessage.success(`重新索引完成，共 ${res.chunks ?? 0} 个切片`)
    else ElMessage.warning(`重索引状态：${res?.status} ${res?.errorMsg || ''}`)
    await Promise.all([loadDocs(), loadSpaces(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || '重新索引失败')
  } finally {
    reindexingId.value = null
  }
}

// 编辑文档
/** 编辑文档弹窗显隐状态 */
const editDocModal = ref(false)
/** 编辑文档表单数据 */
const editDocForm = reactive<any>({ id: 0, name: '', cat: '', version: '', status: '', desc: '', objectName: '' })

/**
 * 打开文档编辑弹窗并回填当前文档字段。
 * @param d 待编辑的文档记录
 */
function openEditDoc(d: any) {
  Object.assign(editDocForm, {
    id: d.id,
    name: d.name,
    cat: d.cat,
    version: d.version,
    status: d.status,
    desc: d.desc || '',
    objectName: d.objectName || '',
  })
  editDocModal.value = true
}

/**
 * 提交文档编辑。
 * 校验名称非空 → 调用 PUT /api/kb/docs/:id 更新元信息 → 成功后关闭弹窗并刷新文档、空间与统计。
 */
async function submitEditDoc() {
  if (!editDocForm.name.trim()) {
    ElMessage.warning('请填写文档名称')
    return
  }
  busy.value = true
  try {
    await http.put(`/api/kb/docs/${editDocForm.id}`, { ...editDocForm })
    ElMessage.success('文档已更新')
    editDocModal.value = false
    await Promise.all([loadDocs(), loadSpaces(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 删除文档：二次确认后调用 DELETE /api/kb/docs/:id（后端同时删除切片、向量与 MinIO 原文件），
 * 成功后刷新文档、空间与统计。
 * @param d 目标文档
 */
async function removeDoc(d: any) {
  try {
    await ElMessageBox.confirm(`确认删除文档「${d.name}」？其切片、向量索引与 MinIO 原始文件将一并删除。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/kb/docs/${d.id}`)
    ElMessage.success('文档已删除')
    await Promise.all([loadDocs(), loadSpaces(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

/**
 * 批量操作文档（发布 / 删除）。
 * 二次确认后调用 POST /api/kb/docs/batch 提交 { action, ids }，
 * 成功提示受影响数量、清空勾选并刷新文档、空间与统计。
 * @param action 'publish' 批量发布 | 'delete' 批量删除
 */
async function batchAction(action: 'publish' | 'delete') {
  if (!selectedIds.value.length) return
  const label = action === 'publish' ? '发布' : '删除'
  try {
    await ElMessageBox.confirm(`确认批量${label}选中的 ${selectedIds.value.length} 份文档？`, `批量${label}`, { type: 'warning' })
  } catch {
    return
  }
  try {
    const res = await http.post('/api/kb/docs/batch', { action, ids: selectedIds.value })
    ElMessage.success(`已${label} ${res?.affected ?? 0} 份文档`)
    selectedIds.value = []
    await Promise.all([loadDocs(), loadSpaces(), loadStats()])
  } catch (e: any) {
    ElMessage.error(e?.message || `批量${label}失败`)
  }
}

// 召回测试
/** 召回测试弹窗显隐状态 */
const recallModal = ref(false)
/** 召回请求进行中标记 */
const recallLoading = ref(false)
/** 召回结果（包含 message、topK、threshold、hits 命中片段列表） */
const recallResult = ref<any>(null)
/** 召回测试表单：测试问题、检索空间、可选 TopK 与阈值 */
const recallForm = reactive({ query: '', spaceId: '', topK: '', threshold: '' })

/**
 * 打开召回测试弹窗：重置表单，默认检索空间为当前选中空间。
 */
function openRecallModal() {
  recallForm.query = ''
  recallForm.spaceId = activeSpace.value ? String(activeSpace.value.id) : ''
  recallForm.topK = ''
  recallForm.threshold = ''
  recallResult.value = null
  recallModal.value = true
}

/**
 * 执行知识召回测试。
 * 校验测试问题非空 → 组装请求体（query，可选 spaceId / topK / threshold）→
 * 调用 POST /api/kb/recall 获取命中片段与相似度并展示；失败时提示检查 Embedding 配置与向量索引。
 */
async function runRecall() {
  if (!recallForm.query.trim()) {
    ElMessage.warning('请输入测试问题')
    return
  }
  recallLoading.value = true
  recallResult.value = null
  try {
    const payload: any = { query: recallForm.query.trim() }
    if (recallForm.spaceId) payload.spaceId = Number(recallForm.spaceId)
    if (recallForm.topK) payload.topK = Number(recallForm.topK)
    if (recallForm.threshold !== '') payload.threshold = Number(recallForm.threshold)
    recallResult.value = await http.post('/api/kb/recall', payload)
  } catch (e: any) {
    ElMessage.error(e?.message || '召回失败，请检查 Embedding 配置与向量索引')
  } finally {
    recallLoading.value = false
  }
}

// 知识库空间
/** 知识空间弹窗显隐状态 */
const spaceModal = ref(false)
const defaultThreshold = computed(() => stats.value.managedQa ? 0.35 : 0.72)
/** 知识空间表单：id=0 表示新建，非 0 表示编辑；cfg 字段平铺为 topK/threshold/model/rerank */
const spaceForm = reactive<any>({ id: 0, name: '', desc: '', color: '#7C5CFC', topK: 5, threshold: defaultThreshold.value, model: '', rerank: '开启' })

/**
 * 打开知识空间弹窗。
 * 传入空间对象为编辑态，回填基础信息与 cfg 配置（topK/threshold/model/rerank），
 * 否则为新建态使用默认值。
 * @param s 可选，待编辑的知识空间
 */
function openSpaceModal(s?: any) {
  Object.assign(spaceForm, {
    id: s?.id || 0,
    name: s?.name || '',
    desc: s?.desc || '',
    color: s?.color || '#7C5CFC',
    topK: s?.cfg?.topK ?? 5,
    threshold: s?.cfg?.threshold ?? defaultThreshold.value,
    model: s?.cfg?.model || '',
    rerank: s?.cfg?.rerank || '开启',
  })
  spaceModal.value = true
}

/**
 * 提交知识空间表单。
 * 校验名称非空 → 组装 payload（将 cfg 嵌套为 { topK, threshold, model, rerank }，数值做兜底转换）
 * → 按 id 新增（POST /api/kb/spaces）或更新（PUT /api/kb/spaces/:id）→ 成功后关闭弹窗并 loadAll 刷新。
 */
async function submitSpace() {
  if (!spaceForm.name.trim()) {
    ElMessage.warning('请填写知识库名称')
    return
  }
  busy.value = true
  try {
    const payload = {
      name: spaceForm.name.trim(),
      desc: spaceForm.desc,
      color: spaceForm.color,
      cfg: {
        topK: Number(spaceForm.topK) || 5,
        threshold: Number(spaceForm.threshold) || defaultThreshold.value,
        model: spaceForm.model,
        rerank: spaceForm.rerank,
      },
    }
    if (spaceForm.id) await http.put(`/api/kb/spaces/${spaceForm.id}`, payload)
    else await http.post('/api/kb/spaces', payload)
    ElMessage.success('知识库已保存')
    spaceModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 删除知识空间：二次确认后调用 DELETE /api/kb/spaces/:id（其下文档与向量索引一并删除），
 * 若删除的是当前选中空间则清空选中，随后 loadAll 刷新。
 * @param s 目标知识空间
 */
async function removeSpace(s: any) {
  try {
    await ElMessageBox.confirm(`确认删除知识库「${s.name}」？其下全部文档与向量索引将一并删除。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/kb/spaces/${s.id}`)
    ElMessage.success('知识库已删除')
    if (activeSpace.value?.id === s.id) activeSpace.value = null
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 页面挂载后加载知识空间、文档与统计数据
onMounted(loadAll)
</script>
