<template>
  <div class="page">
    <!-- 页面头部：标题说明 + 刷新 / 新建应用按钮 -->
    <div class="page-head">
      <div>
        <div class="page-title">本体应用</div>
        <div class="page-desc">基于本体与 Agent 能力封装业务应用：应用广场、设备告警六步研判、场景配置与 DSL 编译（一键生成 API 定义 / SPARQL / Agent 图）、本体 API 目录。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadModel(); loadAll()">{{ loading ? '刷新中...' : '刷新' }}</button>
        <button class="btn btn-sm btn-primary" @click="openAppModal()">＋ 新建应用</button>
      </div>
    </div>

    <!-- 主内容卡片：四个页签（应用广场 / 场景配置 / 本体 API / DSL 编译） -->
    <div class="card flush">
      <div class="tabs" style="margin: 0; padding: 0 14px">
        <div class="tab" :class="{ active: activeTab === 'apps' }" @click="activeTab = 'apps'">应用广场 <span class="muted">{{ apps.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'scenes' }" @click="activeTab = 'scenes'">场景配置 <span class="muted">{{ scenes.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'apis' }" @click="activeTab = 'apis'">本体 API <span class="muted">{{ apis.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'compile' }" @click="activeTab = 'compile'">DSL 编译</div>
      </div>

      <div style="padding: 14px 16px">
        <!-- 应用广场：上方为设备告警研判（六步证据链），下方为业务应用卡片列表 -->
        <template v-if="activeTab === 'apps'">
          <!-- 设备告警研判区：输入设备名称/编号触发六步研判，展示研判结论、处置建议、六步流程与完整证据链时间线 -->
          <div ref="judgeRef" class="card mb14" style="box-shadow: none; background: linear-gradient(135deg, #fbfaff, #f6f3ff)">
            <div class="card-title">
              <span>设备告警研判 · 六步证据链分析</span>
              <span class="sub">LLM + 本体/规则证据链动态生成 · 告警信号 → 性能分析 → 拓扑关联 → 规则匹配 → 根因推理 → 处置建议</span>
            </div>
            <ManagedNotice :model="managedModel" scene="judge" />
            <div class="filter-bar" style="margin-bottom: 12px; background: #fff">
              <label>设备名称 / 编号</label>
              <input v-model="judgeDevice" class="txt w280" placeholder="如 油机 DG003 / 光伏逆变器 PV-0088 / 储能柜 ESS-02" @keydown.enter="runJudge" />
              <button class="btn btn-primary" :disabled="judgeLoading || managedModel === null" @click="runJudge">{{ judgeLoading ? '研判中...' : '开始研判' }}</button>
              <span class="muted fs12">快速选择：</span>
              <span v-for="q in judgeQuick" :key="q" class="quick-chip" @click="judgeQuickPick(q)">{{ q }}</span>
            </div>

            <template v-if="judgeResult">
              <div class="card mb14" style="box-shadow: none">
                <div class="row-between mb12" style="flex-wrap: wrap">
                  <div class="row wrap">
                    <span class="tag blue">研判完成</span>
                    <span class="tag" :class="judgeResult.source === 'llm+ontology+rules' ? 'green' : 'gray'">
                      {{ judgeResult.source === 'llm+ontology+rules' ? 'LLM + 本体/规则证据链' : '规则模板降级' }}
                    </span>
                    <span class="tag" :class="judgeResult.verdict?.includes('建议') ? 'yellow' : 'green'">{{ judgeResult.verdict }}</span>
                    <span class="muted fs12">生成时间：{{ judgeResult.generatedAt }}</span>
                  </div>
                  <span class="muted fs12">{{ judgeResult.device }}</span>
                </div>
                <div v-if="judgeResult.evidenceSummary" class="fs12 muted" style="margin-bottom: 8px">证据链输入：{{ judgeResult.evidenceSummary }}</div>
                <div class="fs13" style="line-height: 1.8; color: var(--text-2); margin-bottom: 10px">{{ judgeResult.notice }}</div>
                <div class="bold" style="color: var(--text); line-height: 1.8; margin-bottom: 10px">{{ judgeResult.summary }}</div>
                <div class="row wrap mb12">
                  <span v-for="i in judgeResult.info || []" :key="i.label" class="chip">{{ i.label }}：{{ i.value }}</span>
                </div>
                <div class="mini-title">处置建议</div>
                <div v-for="(a, i) in judgeResult.actions || []" :key="i" class="list-row" style="padding: 6px 0">
                  <span class="tag" :class="i === 0 ? 'red' : 'gray'">建议 {{ i + 1 }}</span>
                  <span>{{ a }}</span>
                </div>
              </div>

              <!-- 六步流程导航：点击步骤切换下方展示该步骤的摘要、键值与指标 -->
              <div class="mini-title">六步研判流程（点击步骤查看详情）</div>
              <div class="flow-chain mb14">
                <template v-for="(s, i) in judgeResult.steps || []" :key="s.key">
                  <div class="flow-step" :style="selectedJudgeStep && selectedJudgeStep.key === s.key ? { borderColor: 'var(--primary)', background: '#f6f3ff', color: 'var(--primary)' } : {}" @click="selectedJudgeStepKey = s.key">
                    {{ s.title }}
                    <small>{{ s.subtitle }}</small>
                  </div>
                  <span v-if="i < (judgeResult.steps || []).length - 1" class="flow-arr">→</span>
                </template>
              </div>

              <div v-if="selectedJudgeStep" class="card mb14" style="box-shadow: none">
                <div class="row-between mb12" style="margin-bottom: 8px">
                  <div class="row">
                    <span class="tag">{{ selectedJudgeStep.key }}</span>
                    <span class="bold" style="color: var(--text)">{{ selectedJudgeStep.title }}</span>
                  </div>
                  <span class="muted fs12">{{ selectedJudgeStep.subtitle }}</span>
                </div>
                <div class="fs13" style="line-height: 1.8; color: var(--text-2)">{{ selectedJudgeStep.summary }}</div>
                <div class="step-kv">
                  <span v-for="kv in selectedJudgeStep.kv || []" :key="kv.label"><b>{{ kv.label }}</b>：{{ kv.value }}</span>
                </div>
                <div v-if="selectedJudgeStep.metrics && selectedJudgeStep.metrics.length" class="metric-row">
                  <div v-for="m in selectedJudgeStep.metrics" :key="m.label" class="metric-box">
                    <div class="mv">{{ m.value }}<small>{{ m.unit }}</small></div>
                    <div class="ml">{{ m.label }}</div>
                  </div>
                </div>
              </div>

              <!-- 完整证据链时间线：依次展示六个步骤的状态、摘要与键值对 -->
              <div class="mini-title">完整证据链</div>
              <div class="timeline">
                <div v-for="s in judgeResult.steps || []" :key="s.key" class="timeline-item">
                  <div class="timeline-title">
                    {{ s.title }}
                    <span class="tag" :class="s.status === 'done' ? 'green' : 'gray'">{{ s.status === 'done' ? '已完成' : s.status }}</span>
                    <span class="muted fs12" style="font-weight: 400">{{ s.subtitle }}</span>
                  </div>
                  <div class="timeline-sub">{{ s.summary }}</div>
                  <div class="step-kv" style="margin-top: 0">
                    <span v-for="kv in s.kv || []" :key="kv.label"><b>{{ kv.label }}</b>：{{ kv.value }}</span>
                  </div>
                </div>
              </div>
            </template>
            <div v-else class="empty">
              输入设备名称或编号并点击「开始研判」，系统将按能源本体与预置证据链输出六步分析结果。<br />
              支持示例：油机 DG003、光伏逆变器 PV-0088、储能柜 ESS-02，其他输入将使用通用研判模板。
            </div>
          </div>

          <!-- 业务应用卡片区：展示应用图标/名称/类别/类型/状态/描述/调用次数，支持打开研判/对话、编辑、删除 -->
          <div class="row-between mb12">
            <div class="bold">业务应用（{{ apps.length }}）</div>
            <span class="muted fs12">点击应用卡片「打开」进入对话或研判；应用提示词可在编辑中调整</span>
          </div>
          <div class="grid g3">
            <div v-for="app in apps" :key="app.id" class="agent-card">
              <div class="row-between">
                <div class="row">
                  <div class="agent-icon" :style="{ backgroundColor: appColor(app) }">{{ app.icon || app.name?.slice(0, 1) }}</div>
                  <div>
                    <div class="bold" style="color: var(--text)">{{ app.name }}</div>
                    <div class="row wrap mt8" style="gap: 5px">
                      <span class="tag">{{ app.category }}</span>
                      <span class="tag" :class="app.kind === 'judge' ? 'yellow' : 'blue'">{{ app.kind === 'judge' ? '研判类' : '对话类' }}</span>
                      <span v-if="app.config?.agentId" class="tag green">绑定智能体</span>
                      <span v-if="app.config?.workflowDefId" class="tag green">绑定工作流</span>
                    </div>
                  </div>
                </div>
                <span class="tag" :class="app.status === '已发布' ? 'green' : 'gray'">{{ app.status }}</span>
              </div>
              <div class="agent-desc">{{ app.desc }}</div>
              <div class="row-between">
                <span class="muted fs12">
                  累计调用 {{ formatNum(app.callCount) }}
                  <template v-if="app.quotaLimit > 0"> · 配额 {{ formatNum(app.callCount) }}/{{ formatNum(app.quotaLimit) }}</template>
                  <template v-if="app.rateLimitPerMin > 0"> · 限流 {{ app.rateLimitPerMin }}/分钟</template>
                </span>
                <div class="row">
                  <button class="btn btn-sm btn-primary" @click="openApp(app)">{{ app.kind === 'judge' ? '打开研判' : '打开对话' }}</button>
                  <button class="btn btn-sm" @click="openAppModal(app)">编辑</button>
                  <button class="btn btn-sm btn-danger" @click="removeApp(app)">删除</button>
                </div>
              </div>
            </div>
          </div>
          <div v-if="!apps.length" class="empty">暂无本体应用，点击右上角「新建应用」创建</div>
        </template>

        <!-- 场景配置：场景定义「关联对象 + 展示字段 + 扩展配置」，支持直接编译为 API/SPARQL/Agent 图 -->
        <template v-if="activeTab === 'scenes'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">场景配置描述「对象 + 字段」的业务视图，可在 DSL 编译中一键生成 API 定义、SPARQL 查询与 Agent 图定义。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openSceneModal()">＋ 新增场景</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>场景名称</th>
                  <th>关联对象</th>
                  <th>展示字段</th>
                  <th>配置</th>
                  <th style="width: 210px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="s in scenes" :key="s.id">
                  <td class="bold" style="color: var(--text)">{{ s.name }}</td>
                  <td><span class="tag blue">{{ s.object }}</span> <span class="muted fs12">{{ typeName(s.object) }}</span></td>
                  <td class="fs12" style="max-width: 300px">{{ s.fields || '—' }}</td>
                  <td class="fs12 mono muted" style="max-width: 220px; word-break: break-all">{{ JSON.stringify(s.config || {}) }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs btn-ghost" @click="compileScene(s)">编译</button>
                      <button class="btn btn-xs" @click="openSceneModal(s)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeScene(s)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!scenes.length">
                  <td colspan="5"><div class="empty">暂无场景配置</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 本体 API：语义数据服务接口目录（接口名称、方法、路径、依赖本体、状态），支持新增/编辑/删除 -->
        <template v-if="activeTab === 'apis'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">本体 API 由对象类型与场景编译生成，统一通过 /api 网关对外提供语义数据服务。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openApiModal()">＋ 新增 API</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>接口名称</th>
                  <th>方法</th>
                  <th>路径</th>
                  <th>依赖本体</th>
                  <th>状态</th>
                  <th>说明</th>
                  <th style="width: 150px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="a in apis" :key="a.id">
                  <td class="bold" style="color: var(--text)">{{ a.name }}</td>
                  <td><span class="tag" :class="a.method === 'GET' ? 'green' : a.method === 'POST' ? 'blue' : 'yellow'">{{ a.method }}</span></td>
                  <td class="mono fs12">{{ a.path }}</td>
                  <td>{{ a.ontology || '—' }}</td>
                  <td><span class="tag" :class="a.status === '已发布' ? 'green' : 'gray'">{{ a.status }}</span></td>
                  <td style="max-width: 240px">{{ a.desc || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openApiModal(a)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeApi(a)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!apis.length">
                  <td colspan="7"><div class="empty">暂无本体 API</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- DSL 编译：左侧选择场景/对象并配置字段，右侧展示编译生成的 API 定义、SPARQL 与 Agent 图定义 -->
        <template v-if="activeTab === 'compile'">
          <div class="grid g2">
            <div class="card" style="box-shadow: none">
              <div class="card-title">本体 DSL 编译<span class="sub">场景 / 对象 / 字段 → API + SPARQL + Agent 图</span></div>
              <div class="form-grid">
                <div class="field">
                  <label>选择已有场景（可选）</label>
                  <select v-model="compileForm.sceneId" @change="onCompileSceneChange">
                    <option value="">自定义对象与字段</option>
                    <option v-for="s in scenes" :key="s.id" :value="String(s.id)">{{ s.name }}（{{ s.object }}）</option>
                  </select>
                </div>
                <div class="field">
                  <label>场景名称</label>
                  <input v-model="compileForm.name" class="txt" placeholder="如 站点设备全景查询" />
                </div>
                <div class="field">
                  <label>对象类型</label>
                  <select v-model="compileForm.objectName">
                    <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
                  </select>
                </div>
                <div class="field">
                  <label>展示字段（逗号分隔，留空自动取对象属性）</label>
                  <input v-model="compileForm.fields" class="txt" placeholder="如 code,name,businessType,status" />
                </div>
              </div>
              <div class="row mt12">
                <button class="btn btn-primary" :disabled="compileLoading" @click="runCompile">{{ compileLoading ? '编译中...' : '开始编译' }}</button>
                <button class="btn" @click="resetCompile">清空结果</button>
              </div>
              <div class="note">编译结果包含接口定义（路径、入参、响应结构）、SPARQL 查询模板与四节点 Agent 工作流图定义，可直接复制到本体 API 或 AI 工作台使用。</div>
            </div>
            <div class="card" style="box-shadow: none">
              <div class="card-title">
                <span>编译结果</span>
                <span v-if="compileResult" class="sub">{{ compileResult.compiledAt }}</span>
              </div>
              <template v-if="compileResult">
                <div class="row wrap mb12">
                  <span class="tag blue">{{ compileResult.objectType }}</span>
                  <span class="tag">{{ compileResult.scene }}</span>
                  <span v-for="f in compileResult.fields || []" :key="f" class="tag gray">{{ f }}</span>
                </div>
                <div class="mini-title">API 定义</div>
                <pre class="code-block mb12" style="max-height: 200px">{{ JSON.stringify(compileResult.apiDef, null, 2) }}</pre>
                <div class="mini-title">SPARQL 查询</div>
                <pre class="code-block mb12" style="max-height: 220px">{{ compileResult.sparql }}</pre>
                <div class="mini-title">Agent 图定义预览</div>
                <div class="flow-chain mb12">
                  <template v-for="(n, i) in compileResult.agentGraph?.nodes || []" :key="n.id">
                    <div class="flow-step">{{ n.label }}<small>{{ n.type }}</small></div>
                    <span v-if="i < (compileResult.agentGraph?.nodes || []).length - 1" class="flow-arr">→</span>
                  </template>
                </div>
                <pre class="code-block" style="max-height: 200px">{{ JSON.stringify(compileResult.agentGraph, null, 2) }}</pre>
              </template>
              <div v-else class="empty" style="padding: 60px 10px">选择场景或对象后点击「开始编译」，将在此展示 API 定义、SPARQL 与 Agent 图定义</div>
            </div>
          </div>
        </template>
      </div>
    </div>

    <!-- 应用弹窗：配置应用基础信息、系统提示词、绑定知识空间/推理模型/工具/Skills -->
    <Modal v-model="appModal" :title="appForm.id ? '编辑应用' : '新建应用'" width="wide">
      <div class="form-grid">
        <div class="field"><label>应用名称 *</label><input v-model="appForm.name" class="txt" /></div>
        <div class="field">
          <label>应用类别</label>
          <select v-model="appForm.category"><option>运维类</option><option>经营类</option><option>优化类</option><option>通用类</option></select>
        </div>
        <div class="field">
          <label>应用类型</label>
          <select v-model="appForm.kind"><option value="chat">对话类（Agent 对话）</option><option value="judge">研判类（设备告警研判）</option></select>
        </div>
        <div class="field"><label>图标文字</label><input v-model="appForm.icon" class="txt" maxlength="2" placeholder="单个汉字或字符" /></div>
        <div class="field"><label>状态</label><select v-model="appForm.status"><option>已发布</option><option>草稿</option></select></div>
        <div class="field"><label>排序色值</label><input v-model="appForm.color" class="txt" placeholder="#7C5CFC" /></div>
        <div class="field full"><label>应用描述</label><textarea v-model="appForm.desc" class="txt" rows="2"></textarea></div>
        <div class="field full">
          <label>能力绑定（绑定后对话按绑定对象执行，应用只负责入口、配额、API Key 与调用统计）</label>
          <select v-model="appForm.bindingType">
            <option value="none">不绑定（使用应用自身对话配置）</option>
            <option value="agent">绑定业务智能体</option>
            <option value="workflow">绑定工作流发布版本</option>
          </select>
        </div>
        <div v-if="appForm.bindingType === 'agent'" class="field full">
          <label>业务智能体</label>
          <select v-model="appForm.bindAgentId">
            <option :value="null">请选择业务智能体</option>
            <option v-for="a in bizAgents" :key="a.id" :value="a.id">
              {{ a.name }}{{ a.workflowName ? '（编排：' + a.workflowName + (a.workflowVersion ? ' · ' + a.workflowVersion : '') + '）' : '（普通对话）' }}
            </option>
          </select>
        </div>
        <div v-if="appForm.bindingType === 'workflow'" class="field full">
          <label>工作流发布版本</label>
          <select v-model="appForm.workflowVersionId">
            <option :value="null">请选择已发布工作流版本</option>
            <option v-for="w in workflowOptions" :key="w.versionId" :value="w.versionId">{{ w.name }} · {{ w.version }}</option>
          </select>
        </div>
        <div v-if="appForm.bindingType !== 'none'" class="field full">
          <div class="note">绑定时，应用对话会复用业务智能体或工作流发布版本的能力（含本体节点、Skill、工具、LLM 等），本应用的提示词/知识空间/工具/Skills 配置不生效。</div>
        </div>
        <template v-if="appForm.bindingType === 'none'">
          <div class="field full"><label>系统提示词（对话类生效）</label><textarea v-model="appForm.prompt" class="txt" rows="3"></textarea></div>
          <div class="field">
            <label>绑定知识空间（不选默认全部）</label>
            <select v-model="appForm.spaceIds" multiple class="multi-select">
              <option v-for="s in spaces" :key="s.id" :value="s.id">{{ s.name }}</option>
            </select>
          </div>
          <div class="field">
            <label>绑定推理模型</label>
            <input v-if="managedModel" class="txt" :value="managedModel + '（服务端托管）'" readonly />
            <select v-else v-model="appForm.model">
              <option value="">默认（环境变量 LLM_MODEL）</option>
              <option v-for="m in modelOptions" :key="m.id" :value="m.name">{{ m.name }}（{{ m.provider }}）</option>
            </select>
          </div>
          <div v-if="!managedModel" class="field full">
            <label>启用工具（不选默认全部已启用工具）</label>
            <div class="check-grid">
              <label v-for="t in enabledTools" :key="t.id" class="check-item">
                <input type="checkbox" :value="t.name" v-model="appForm.tools" /> {{ t.name }}
              </label>
            </div>
          </div>
          <div class="field full">
            <label>启用 Skills（不选默认全部已启用 Skills）</label>
            <div class="check-grid">
              <label v-for="s in enabledSkills" :key="s.id" class="check-item" :title="s.trigger">
                <input type="checkbox" :value="s.name" v-model="appForm.skills" /> {{ s.name }}
              </label>
            </div>
          </div>
        </template>
        <div class="field"><label>总调用配额（0 表示不限）</label><input v-model.number="appForm.quotaLimit" type="number" min="0" class="txt" /></div>
        <div class="field"><label>每分钟调用上限（0 表示不限）</label><input v-model.number="appForm.rateLimitPerMin" type="number" min="0" class="txt" /></div>
      </div>
      <template #footer>
        <button class="btn" @click="appModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitApp">保存</button>
      </template>
    </Modal>

    <!-- 场景弹窗：编辑场景名称、关联对象、展示字段与扩展配置 JSON -->
    <Modal v-model="sceneModal" :title="sceneForm.id ? '编辑场景配置' : '新增场景配置'" width="wide">
      <div class="form-grid">
        <div class="field"><label>场景名称 *</label><input v-model="sceneForm.name" class="txt" /></div>
        <div class="field">
          <label>关联对象</label>
          <select v-model="sceneForm.object">
            <option value="">请选择</option>
            <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
          </select>
        </div>
        <div class="field full"><label>展示字段（逗号分隔）</label><input v-model="sceneForm.fields" class="txt" placeholder="如 code,name,businessType,status" /></div>
        <div class="field full"><label>扩展配置（JSON，可选）</label><textarea v-model="sceneForm.configText" class="txt mono" rows="3" placeholder='{"layout":"table","pageSize":20}'></textarea></div>
      </div>
      <template #footer>
        <button class="btn" @click="sceneModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitScene">保存</button>
      </template>
    </Modal>

    <!-- API 弹窗：编辑接口名称、请求方法、路径、依赖本体、状态与说明 -->
    <Modal v-model="apiModal" :title="apiForm.id ? '编辑本体 API' : '新增本体 API'" width="wide">
      <div class="form-grid">
        <div class="field"><label>接口名称 *</label><input v-model="apiForm.name" class="txt" /></div>
        <div class="field">
          <label>请求方法</label>
          <select v-model="apiForm.method"><option>GET</option><option>POST</option><option>PUT</option><option>DELETE</option></select>
        </div>
        <div class="field full"><label>接口路径</label><input v-model="apiForm.path" class="txt mono" placeholder="/api/ontology/site/query" /></div>
        <div class="field"><label>依赖本体</label><input v-model="apiForm.ontology" class="txt" placeholder="如 Site,Device" /></div>
        <div class="field"><label>状态</label><select v-model="apiForm.status"><option>已发布</option><option>草稿</option></select></div>
        <div class="field full"><label>说明</label><input v-model="apiForm.desc" class="txt" /></div>
      </div>
      <template #footer>
        <button class="btn" @click="apiModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitApi">保存</button>
      </template>
    </Modal>

    <!-- 应用对话抽屉：Teleport 挂载到 body，左侧会话历史列表，右侧消息流（含命中 Skill 与工具调用卡片）与输入区 -->
    <Teleport to="body">
      <div v-if="chatOpen" class="drawer-mask" @click.self="closeChat">
        <div class="drawer-box app-drawer">
          <div class="drawer-head">
            <div class="row" style="min-width: 0">
              <div class="agent-icon" :style="{ backgroundColor: appColor(chatApp), width: '34px', height: '34px', flexBasis: '34px', fontSize: '14px', borderRadius: '10px' }">{{ chatApp?.icon || '应' }}</div>
              <div style="min-width: 0">
                <div class="bold ellipsis" style="color: var(--text)">{{ chatApp?.name }}</div>
                <div class="fs12 muted ellipsis">
                  {{ chatApp?.desc }} · 知识空间 {{ (chatApp?.config?.spaceIds || []).length || '全部' }}
                  <template v-if="managedModel"> · {{ managedModel }}</template>
                  <template v-else> · 工具 {{ (chatApp?.config?.tools || []).length || '默认' }} · 模型 {{ chatApp?.config?.model || '默认' }}</template>
                </div>
              </div>
            </div>
            <div class="modal-close" @click="closeChat">×</div>
          </div>
          <div class="app-chat-shell">
            <!-- 会话侧栏：展示历史会话（标题/消息数/更新时间），支持新建、切换、重命名、删除 -->
            <div class="session-pane">
              <div class="row-between" style="margin-bottom: 8px">
                <span class="bold fs13">会话历史</span>
                <button class="btn btn-xs btn-primary" @click="newAppSession">＋ 新会话</button>
              </div>
              <div class="session-list">
                <div
                  v-for="s in appSessions"
                  :key="s.id"
                  class="session-item"
                  :class="{ active: currentAppSessionId === s.id }"
                  @click="openAppSession(s)"
                >
                  <div class="session-title ellipsis" :title="s.title">{{ s.title || '新会话' }}</div>
                  <div class="session-meta">{{ s.messageCount || 0 }} 条 · {{ formatTime(s.updatedAt) }}</div>
                  <div class="session-actions" @click.stop>
                    <button class="btn btn-xs" @click="renameAppSession(s)">重命名</button>
                    <button class="btn btn-xs btn-danger" :disabled="chatStreaming" @click="removeAppSession(s)">删除</button>
                  </div>
                </div>
                <div v-if="!appSessions.length" class="fs12 muted" style="padding: 10px 4px">暂无历史会话，发送问题后自动保存</div>
              </div>
            </div>
            <!-- 对话主区：消息流展示用户/AI 气泡、命中的 Skill 标签与工具调用卡片；底部为输入框与发送/停止按钮 -->
            <div class="chat-main">
              <div class="drawer-body" ref="chatBodyEl">
                <div v-if="!chatMessages.length" class="empty" style="padding: 40px 12px">
                  {{ chatApp?.category }} · {{ chatApp?.name }}<br />
                  <template v-if="managedModel">提问后将自动检索已审核的知识片段，结合应用提示词与技能生成回答。</template>
                  <template v-else>输入业务问题开始对话，可调用绑定知识空间、工具与 Skills。</template><br />
                  <span class="muted">回答将自动保存到当前会话。</span>
                </div>
                <div v-for="(m, i) in chatMessages" :key="m.id || i" class="msg" :class="m.role === 'user' ? 'user' : ''">
                  <div class="msg-avatar">{{ m.role === 'user' ? '我' : 'AI' }}</div>
                  <AgentBubble :message="m" />
                </div>
              </div>
              <div class="drawer-foot">
                <ManagedNotice :model="managedModel" />
                <div class="chat-input-row">
                  <textarea v-model="chatInput" :disabled="chatStreaming" placeholder="输入问题，Enter 发送，Shift+Enter 换行" @keydown.enter.exact.prevent="sendChat"></textarea>
                  <button v-if="chatStreaming" class="btn btn-danger" @click="stopChat">停止</button>
                  <button v-else class="btn btn-primary" :disabled="!chatInput.trim() || managedModel === null" @click="sendChat">发送</button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'
import AgentBubble from '../components/AgentBubble.vue'
import ManagedNotice from '../components/ManagedNotice.vue'
import { useManagedModel } from '../utils/managedModel'
import { useAgentChat } from '../utils/agentChat'

const { managedModel, loadModel } = useManagedModel()

// 全量加载中标记（禁用刷新按钮）与表单提交中标记
const loading = ref(false)
const busy = ref(false)
// 当前激活页签：apps 应用广场 / scenes 场景配置 / apis 本体 API / compile DSL 编译
const activeTab = ref('apps')

// 应用、场景、本体 API 列表
const apps = ref<any[]>([])
const scenes = ref<any[]>([])
const apis = ref<any[]>([])
// 下拉可选项：本体对象类型、知识空间、工具、Skills、模型配置
const objects = ref<any[]>([])
const spaces = ref<any[]>([])
const tools = ref<any[]>([])
const skills = ref<any[]>([])
const models = ref<any[]>([])
// 应用能力绑定下拉：业务智能体列表、已发布工作流版本列表（用于应用绑定业务智能体或工作流版本）
const bizAgents = ref<any[]>([])
const workflowOptions = ref<any[]>([])
// 仅已启用工具 / 已启用 Skills，用于应用弹窗中的复选框选项
const enabledTools = computed(() => tools.value.filter((t) => t.on))
const enabledSkills = computed(() => skills.value.filter((s) => s.on))
// 可选推理模型：排除停用模型、向量嵌入模型与名称含 embedding 的模型
const modelOptions = computed(() => models.value.filter((m) => m.on && m.role !== '向量嵌入' && !String(m.name || '').toLowerCase().includes('embedding')))

// 将时间字符串截取为 MM-DD HH:mm 形式用于会话列表展示
function formatTime(v: any) {
  if (!v) return ''
  const s = String(v).replace('T', ' ')
  return s.length > 16 ? s.slice(5, 16) : s
}

// 应用卡片默认配色盘（应用未配置颜色时按索引循环取色）
const appPalette = ['#7C5CFC', '#2E7CF6', '#22A06B', '#F2A93B', '#0EA5A5', '#E5484D']

// 计算应用卡片颜色：优先使用应用自身 color，否则按其在列表中的索引从调色盘取色
function appColor(app: any) {
  const idx = apps.value.findIndex((a) => a.id === app?.id)
  return (app as any)?.color || appPalette[(idx >= 0 ? idx : 0) % appPalette.length]
}

// 根据对象标识解析中文名称，未找到时回退为原始标识
function typeName(code: string) {
  const o = objects.value.find((x) => x.code === code)
  return o ? o.cn : code || '—'
}

// 数字千分位格式化（中文区域），非法值回退为 0
function formatNum(v: any) {
  const n = Number(v || 0)
  return Number.isNaN(n) ? '0' : n.toLocaleString('zh-CN')
}

// 并行加载应用、场景、API、本体对象、知识空间、工具、Skills、模型等全部数据；
// 前 4 项（应用/场景/API/对象）失败时提示错误，其余选项数据失败则静默忽略
async function loadAll() {
  loading.value = true
  try {
    const res = await Promise.allSettled([
      http.get('/api/apps'),
      http.get('/api/apps/scenes'),
      http.get('/api/apps/apis'),
      http.get('/api/ontology/objects'),
      http.get('/api/kb/spaces'),
      http.get('/api/agent/tools'),
      http.get('/api/agent/skills'),
      (JSON.parse(localStorage.getItem('ontology_user') || '{}')?.roleCode === 'readonly' ? Promise.resolve([]) : http.get('/api/agent/models')),
      (JSON.parse(localStorage.getItem('ontology_user') || '{}')?.roleCode === 'readonly' ? Promise.resolve([]) : http.get('/api/agent/biz')),
      http.get('/api/workflow/published'),
    ])
    const setters = [
      (v: any) => (apps.value = v || []),
      (v: any) => (scenes.value = v || []),
      (v: any) => (apis.value = v || []),
      (v: any) => (objects.value = v || []),
      (v: any) => (spaces.value = v || []),
      (v: any) => (tools.value = v || []),
      (v: any) => (skills.value = v || []),
      (v: any) => (models.value = v || []),
      (v: any) => (bizAgents.value = v || []),
      (v: any) => (workflowOptions.value = v || []),
    ]
    let failed = false
    res.forEach((r, i) => {
      if (r.status === 'fulfilled') setters[i](r.value)
      else if (i < 4) failed = true
    })
    if (failed) ElMessage.error('部分应用数据加载失败')
  } finally {
    loading.value = false
  }
}

// ==================== 设备告警研判 ====================
// 研判区容器引用（用于打开研判应用时滚动定位）、输入设备、加载标记、研判结果、当前选中步骤 key 与快捷示例设备
const judgeRef = ref<HTMLElement | null>(null)
const judgeDevice = ref('油机 DG003')
const judgeLoading = ref(false)
const judgeResult = ref<any>(null)
const selectedJudgeStepKey = ref('')
const judgeQuick = ['油机 DG003', '光伏逆变器 PV-0088', '储能柜 ESS-02', '未知设备 X-01']

// 当前选中的研判步骤：按 selectedJudgeStepKey 查找，未命中时回退到第一个步骤
const selectedJudgeStep = computed(() => {
  const steps = judgeResult.value?.steps || []
  return steps.find((s: any) => s.key === selectedJudgeStepKey.value) || steps[0] || null
})

// 点击快捷示例设备：填入设备并立即发起研判
function judgeQuickPick(q: string) {
  if (judgeLoading.value) return
  judgeDevice.value = q
  runJudge()
}

// 发起设备告警研判：POST /api/apps/alarm-judge 获取六步证据链结果，默认选中第一步；
// 失败时清空结果并提示错误
async function runJudge() {
  if (judgeLoading.value || managedModel.value === null) return
  if (!judgeDevice.value.trim()) {
    ElMessage.warning('请输入设备名称或设备编号')
    return
  }
  judgeLoading.value = true
  try {
    judgeResult.value = await http.post('/api/apps/alarm-judge', { device: judgeDevice.value.trim() })
    selectedJudgeStepKey.value = judgeResult.value?.steps?.[0]?.key || ''
  } catch (e: any) {
    judgeResult.value = null
    ElMessage.error(e?.message || '研判失败')
  } finally {
    judgeLoading.value = false
  }
}

// ==================== 应用 CRUD ====================
// 应用弹窗状态与表单（id=0 表示新建；config 相关字段为 spaceIds/tools/skills/model）
const appModal = ref(false)
const appForm = reactive<any>({
  id: 0,
  name: '',
  category: '运维类',
  kind: 'chat',
  icon: '',
  status: '已发布',
  desc: '',
  prompt: '',
  color: '#7C5CFC',
  spaceIds: [],
  tools: [],
  skills: [],
  model: '',
  // 能力绑定：none=应用自身对话配置 / agent=绑定业务智能体 / workflow=绑定已发布工作流版本
  bindingType: 'none',
  bindAgentId: null,
  workflowVersionId: null,
  // 应用级配额与分钟限流（0 表示不限）
  quotaLimit: 0,
  rateLimitPerMin: 0,
})

// 打开应用弹窗：传入 app 为编辑（回填 config 中的绑定配置与配额），否则新建并使用默认提示词
function openAppModal(app?: any) {
  const cfg = app?.config || {}
  const bindingType = cfg.agentId ? 'agent' : (cfg.workflowDefId ? 'workflow' : 'none')
  Object.assign(appForm, {
    id: app?.id || 0,
    name: app?.name || '',
    category: app?.category || '运维类',
    kind: app?.kind || 'chat',
    icon: app?.icon || '',
    status: app?.status || '已发布',
    desc: app?.desc || '',
    prompt: app?.prompt || '你是能源运营业务应用助手，请结合本体与知识库回答业务问题。',
    color: app?.color || appPalette[apps.value.length % appPalette.length],
    spaceIds: [...(cfg.spaceIds || [])],
    tools: [...(cfg.tools || [])],
    skills: [...(cfg.skills || [])],
    model: cfg.model || '',
    bindingType,
    bindAgentId: cfg.agentId ? Number(cfg.agentId) : null,
    workflowVersionId: cfg.workflowVersionId ? Number(cfg.workflowVersionId) : null,
    quotaLimit: Number(app?.quotaLimit || 0),
    rateLimitPerMin: Number(app?.rateLimitPerMin || 0),
  })
  appModal.value = true
}

// 保存应用：未绑定时把空间/工具/Skills/模型组装进 config；绑定业务智能体或工作流发布版本时只写绑定字段，
// 有 id 走 PUT /api/apps/{id}，否则 POST /api/apps
async function submitApp() {
  if (!appForm.name.trim()) {
    ElMessage.warning('请填写应用名称')
    return
  }
  // 绑定配置校验：业务智能体必须选择；工作流必须选择已发布版本并自动带上 defId/versionId/version 文本
  const config: any = appForm.bindingType === 'none'
    ? {
        spaceIds: appForm.spaceIds || [],
        tools: appForm.tools || [],
        skills: appForm.skills || [],
        model: appForm.model || '',
      }
    : {}
  if (appForm.bindingType === 'agent') {
    if (!appForm.bindAgentId) {
      ElMessage.warning('请选择要绑定的业务智能体')
      return
    }
    config.agentId = appForm.bindAgentId
  } else if (appForm.bindingType === 'workflow') {
    const wf = workflowOptions.value.find((w: any) => Number(w.versionId) === Number(appForm.workflowVersionId))
    if (!wf) {
      ElMessage.warning('请选择已发布的工作流版本')
      return
    }
    config.workflowDefId = wf.defId
    config.workflowVersionId = wf.versionId
    config.workflowVersion = wf.version
  }
  busy.value = true
  try {
    const payload = {
      id: appForm.id,
      name: appForm.name.trim(),
      category: appForm.category,
      kind: appForm.kind,
      icon: appForm.icon,
      status: appForm.status,
      desc: appForm.desc,
      prompt: appForm.prompt,
      color: appForm.color,
      quotaLimit: Number(appForm.quotaLimit) || 0,
      rateLimitPerMin: Number(appForm.rateLimitPerMin) || 0,
      config,
    }
    if (appForm.id) await http.put(`/api/apps/${appForm.id}`, payload)
    else await http.post('/api/apps', payload)
    ElMessage.success('应用已保存')
    appModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除应用（二次确认后删除并刷新全部数据）
async function removeApp(app: any) {
  try {
    await ElMessageBox.confirm(`确认删除应用「${app.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/apps/${app.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 打开应用：研判类应用滚动到告警研判区；对话类应用打开对话抽屉
function openApp(app: any) {
  if (app.kind === 'judge') {
    activeTab.value = 'apps'
    if (managedModel.value === '') {
      judgeDevice.value = '油机 DG003'
      runJudge()
    }
    nextTick(() => judgeRef.value?.scrollIntoView({ behavior: 'smooth', block: 'start' }))
  } else {
    openChat(app)
  }
}

// ==================== 应用对话 ====================
const {
  chatOpen, agent: chatApp, chatMessages, chatInput, chatStreaming, chatBodyEl, sessions: appSessions,
  currentSessionId: currentAppSessionId, loadSessions: loadAppSessions, openChat, closeChat, stopChat,
  newSession: newAppSession, openSession: openAppSession, sendChat,
} = useAgentChat('app', managedModel, loadAll)

// 重命名会话：弹窗输入新标题后 PUT /api/agent/sessions/{id}，成功后刷新会话列表
async function renameAppSession(s: any) {
  try {
    const res: any = await ElMessageBox.prompt('请输入新的会话标题', '重命名会话', {
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValue: s.title || '',
      inputPlaceholder: '会话标题',
    })
    const title = String(res?.value || '').trim()
    if (!title) {
      ElMessage.warning('标题不能为空')
      return
    }
    await http.put(`/api/agent/sessions/${s.id}`, { title })
    ElMessage.success('已重命名')
    if (chatApp.value) await loadAppSessions(chatApp.value)
  } catch {
    // cancelled
  }
}

// 删除会话：确认后调用删除接口；若删除的是当前会话则清空消息区，并刷新会话列表
async function removeAppSession(s: any) {
  try {
    await ElMessageBox.confirm(`确认删除会话「${s.title || '新会话'}」及其消息记录？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/agent/sessions/${s.id}`)
    if (currentAppSessionId.value === s.id) {
      currentAppSessionId.value = 0
      chatMessages.value = []
    }
    ElMessage.success('会话已删除')
    if (chatApp.value) await loadAppSessions(chatApp.value)
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// ==================== 场景 CRUD ====================
// 场景弹窗状态与表单（configText 为扩展配置 JSON 文本）
const sceneModal = ref(false)
const sceneForm = reactive<any>({ id: 0, name: '', object: '', fields: '', configText: '' })

// 打开场景弹窗：传入 s 为编辑，否则新增并默认选中首个对象类型
function openSceneModal(s?: any) {
  Object.assign(sceneForm, {
    id: s?.id || 0,
    name: s?.name || '',
    object: s?.object || objects.value[0]?.code || '',
    fields: s?.fields || '',
    configText: s?.config && Object.keys(s.config).length ? JSON.stringify(s.config, null, 2) : '',
  })
  sceneModal.value = true
}

// 保存场景配置：校验名称与扩展配置 JSON 合法性，有 id 走 PUT，否则 POST
async function submitScene() {
  if (!sceneForm.name.trim()) {
    ElMessage.warning('请填写场景名称')
    return
  }
  let config: any = {}
  if (sceneForm.configText.trim()) {
    try {
      config = JSON.parse(sceneForm.configText)
    } catch {
      ElMessage.error('扩展配置必须是合法的 JSON')
      return
    }
  }
  busy.value = true
  try {
    const payload = { name: sceneForm.name.trim(), object: sceneForm.object, fields: sceneForm.fields, config }
    if (sceneForm.id) await http.put(`/api/apps/scenes/${sceneForm.id}`, payload)
    else await http.post('/api/apps/scenes', payload)
    ElMessage.success('场景已保存')
    sceneModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除场景配置（二次确认后删除并刷新数据）
async function removeScene(s: any) {
  try {
    await ElMessageBox.confirm(`确认删除场景「${s.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/apps/scenes/${s.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// ==================== API CRUD ====================
// 本体 API 弹窗状态与表单（id=0 表示新增）
const apiModal = ref(false)
const apiForm = reactive<any>({ id: 0, name: '', method: 'GET', path: '', ontology: '', status: '已发布', desc: '' })

// 打开 API 弹窗：传入 a 为编辑，否则新增
function openApiModal(a?: any) {
  Object.assign(apiForm, { id: a?.id || 0, name: a?.name || '', method: a?.method || 'GET', path: a?.path || '', ontology: a?.ontology || '', status: a?.status || '已发布', desc: a?.desc || '' })
  apiModal.value = true
}

// 保存本体 API：有 id 走 PUT 更新，否则 POST 新增
async function submitApi() {
  if (!apiForm.name.trim()) {
    ElMessage.warning('请填写接口名称')
    return
  }
  busy.value = true
  try {
    if (apiForm.id) await http.put(`/api/apps/apis/${apiForm.id}`, { ...apiForm })
    else await http.post('/api/apps/apis', { ...apiForm })
    ElMessage.success('API 已保存')
    apiModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除本体 API（二次确认后删除并刷新数据）
async function removeApi(a: any) {
  try {
    await ElMessageBox.confirm(`确认删除接口「${a.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/apps/apis/${a.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// ==================== DSL 编译 ====================
// 编译表单（场景 ID、场景名称、对象类型、展示字段）、编译中标记与编译结果
const compileForm = reactive<any>({ sceneId: '', name: '', objectName: 'Site', fields: '' })
const compileLoading = ref(false)
const compileResult = ref<any>(null)

// 选择已有场景时，自动回填场景名称、对象类型与展示字段
function onCompileSceneChange() {
  const s = scenes.value.find((x) => String(x.id) === String(compileForm.sceneId))
  if (s) {
    compileForm.name = s.name
    compileForm.objectName = s.object
    compileForm.fields = s.fields || ''
  }
}

// 清空编译结果
function resetCompile() {
  compileResult.value = null
}

// 从场景列表直接编译：切换到 DSL 编译页签，回填场景配置并立即编译
function compileScene(s: any) {
  activeTab.value = 'compile'
  compileForm.sceneId = String(s.id)
  compileForm.name = s.name
  compileForm.objectName = s.object
  compileForm.fields = s.fields || ''
  runCompile()
}

// 执行 DSL 编译：POST /api/apps/compile 传入场景/对象/字段，返回 API 定义、SPARQL 与 Agent 图定义
async function runCompile() {
  compileLoading.value = true
  try {
    const payload: any = {
      name: compileForm.name,
      objectName: compileForm.objectName,
      fields: compileForm.fields,
    }
    if (compileForm.sceneId) payload.sceneId = Number(compileForm.sceneId)
    compileResult.value = await http.post('/api/apps/compile', payload)
    ElMessage.success('DSL 编译完成')
  } catch (e: any) {
    ElMessage.error(e?.message || '编译失败')
  } finally {
    compileLoading.value = false
  }
}

// 页面初始化时加载全部应用相关数据
onMounted(loadAll)
</script>

<style scoped>
.app-drawer {
  width: 920px;
  max-width: 96vw;
}
.app-chat-shell {
  flex: 1;
  min-height: 0;
  display: flex;
}
.session-pane {
  width: 200px;
  flex: 0 0 200px;
  border-right: 1px solid var(--line);
  padding: 12px 10px;
  overflow-y: auto;
  background: #fcfbff;
}
.session-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.session-item {
  border: 1px solid var(--line);
  border-radius: 9px;
  padding: 8px 9px;
  cursor: pointer;
  background: #fff;
  transition: all 0.15s;
}
.session-item:hover {
  border-color: var(--primary);
}
.session-item.active {
  border-color: var(--primary);
  background: #f6f3ff;
}
.session-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text);
}
.session-meta {
  font-size: 11px;
  color: var(--text-3);
  margin: 3px 0 5px;
}
.session-actions {
  display: flex;
  gap: 4px;
}
.chat-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
}
.multi-select {
  min-height: 72px;
  height: auto;
}
.check-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 14px;
  padding: 6px 0;
}
.check-item {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12.5px;
  color: var(--text-2);
  cursor: pointer;
}
</style>
