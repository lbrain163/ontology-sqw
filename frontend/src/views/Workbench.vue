<template>
  <div class="page workbench" :class="{ 'wb-open': currentDefId, 'wb-focused': focused }">
    <header v-if="!currentDefId" class="wb-head">
      <div>
        <h1 class="page-title">{{ openApprovals ? '人工审核' : 'AI 工作台' }}</h1>
        <p v-if="!openApprovals">在白板上编排工作流，试问并发布后，交给业务智能体使用。</p>
      </div>
      <div class="page-actions">
        <button v-if="openApprovals" class="btn" :disabled="locked" @click="router.push('/workbench')">返回工作流列表</button>
        <button class="btn" :disabled="locked" @click="refreshAll()"><Refresh />刷新</button>
        <button class="btn btn-primary" :disabled="locked" @click="openNewDefModal()">＋ 新建工作流</button>
      </div>
    </header>
    <section v-if="!currentDefId && !openApprovals" class="wb-list" aria-label="工作流列表">
      <div class="row-between">
        <b>工作流列表（{{ visibleDefs.length }}）</b>
        <input v-model="search" type="search" class="txt" aria-label="搜索工作流" placeholder="搜索名称或编号" />
      </div>
      <nav v-if="visibleDefs.length" aria-label="选择工作流">
        <button v-for="d in visibleDefs" :key="d.id" class="card wb-entry" :disabled="locked"
          :title="d.name + ' · ' + d.code" @click="router.push({ query: { defId: String(d.id) } })">
          <span class="row-between">
            <strong class="ellipsis">{{ d.name }}</strong>
            <ArrowRight />
          </span>
          <span class="ellipsis">{{ d.code }}</span>
          <span class="wb-preview">
            <NodeIcon v-for="node in previewNodes(d.graph)" :key="node.id" :kind="node.type || node.kind" :size="26" />
            <span>{{ d.graph?.nodes?.length || 0 }} 个节点</span>
          </span>
          <span class="row-between wb-entry-foot">
            <span><i :class="{ live: d.latestVersion || d.status === '已发布' }"></i>
              {{ d.latestVersion || d.status || '草稿' }}
              <template v-if="d.draftChanged && d.latestVersion"> · 有草稿</template>
            </span>
            <span v-if="d.agents?.length">{{ d.agents.length }} 个智能体</span>
          </span>
        </button>
      </nav>
      <p v-else class="empty">{{ busy ? '正在加载…' : search ? '没有匹配的工作流' : '暂无工作流，请点击「新建工作流」' }}</p>
    </section>
    <section v-else class="card flush wb-current">
      <header v-if="currentDefId" class="wb-tools">
        <div class="wb-identity">
          <button class="wb-icon wb-back" aria-label="返回工作流列表" title="返回工作流列表" :disabled="locked" @click="router.push('/workbench')"><Back /></button>
          <button class="wb-title" :title="currentDefName + ' · 编辑名称和说明'" aria-label="编辑工作流名称和说明"
            :disabled="locked" @click="editDetails">
            <span class="ellipsis">{{ currentDefName }}</span><EditPen />
          </button>
          <span v-if="versions.length" class="tag green">{{ versions[0].version }} 已发布</span>
          <span v-if="dirty || draftChanged || !versions.length" class="tag yellow">{{ dirty ? '未保存' : versions.length ? '草稿有变更' : '草稿' }}</span>
        </div>
        <div class="page-actions">
          <button class="btn" :disabled="locked" @click="saveDraft()">保存草稿</button>
          <button class="btn btn-ghost" :disabled="busy" @click="openTrial()"><ChatDotRound />{{ runStreaming ? '查看试问' : '试问' }}</button>
          <button class="btn" :disabled="locked" title="使用 JSON 参数运行" @click="openRunModal"><VideoPlay />试运行</button>
          <button class="btn btn-primary" :disabled="locked" @click="openPublish"><Promotion />发布</button>
          <el-dropdown trigger="click" :disabled="locked">
            <button class="wb-icon" aria-label="更多" title="更多" :disabled="locked"><MoreFilled /></button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item @click="validateCurrent">校验图定义</el-dropdown-item>
                <el-dropdown-item @click="openVersionsModal">版本历史（{{ versions.length }}）</el-dropdown-item>
                <el-dropdown-item @click="openOpsModal">调度与容错</el-dropdown-item>
                <el-dropdown-item @click="refreshAll()">刷新</el-dropdown-item>
                <el-dropdown-item @click="openNewDefModal()">新建工作流</el-dropdown-item>
                <el-dropdown-item divided @click="removeCurrentDef"><span style="color:var(--red)">删除工作流</span></el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </header>

      <nav v-if="currentDefId" class="tabs wb-tabs" aria-label="工作流视图">
        <button class="tab" :class="{ active: activeTab === 'canvas' }" @click="switchTab('canvas')"><Share />编排白板</button>
        <button class="tab" :class="{ active: activeTab === 'runs' }" @click="switchTab('runs')">运行记录 <span>{{ stats.runs ?? runs.length }}</span></button>
        <button class="tab" :class="{ active: activeTab === 'approvals' }" @click="switchTab('approvals')">人工审核 <span>{{ stats.pendingApprovals ?? 0 }}</span></button>
        <button class="tab" :class="{ active: activeTab === 'meta' }" @click="switchTab('meta')">工具与模型</button>
        <div class="wb-links">
          <span v-if="!references.length" class="wb-muted">尚未关联智能体</span>
          <el-dropdown v-else trigger="click">
            <button class="wb-link">
              <Link /><span class="ellipsis">{{ references.length === 1 ? references[0].name : references.length + ' 个智能体引用' }}</span><ArrowDown />
            </button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item v-for="a in references" :key="a.id" :disabled="a.status && a.status !== '运行中'"
                  @click="openAgentApp(a.id)">
                  {{ a.name }} · {{ a.workflowVersion }} · {{ a.status && a.status !== '运行中' ? a.status : '打开对话' }}
                </el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
          <button class="wb-link" :aria-pressed="focused" :title="focused ? '退出全屏（Esc）' : '全屏编排'" @click="focused = !focused">
            <FullScreen />{{ focused ? '退出全屏' : '全屏编排' }}
          </button>
        </div>
      </nav>

      <div :class="visibleTab === 'canvas' ? 'wb-editor' : 'other-tabs'">
        <template v-if="visibleTab === 'canvas'">
          <div v-if="unreachable.length" class="wb-warning">
            以下节点无法从开始节点到达，请检查连线
            <button v-for="n in unreachable" :key="n.id" class="btn btn-xs" @click="focusNode(n.id)">{{ n.data.label }}</button>
          </div>
          <div class="wb-layout">
            <aside v-if="paletteOpen" class="wb-palette" aria-label="节点库">
              <div class="row-between">
                <strong>节点库</strong>
                <button class="wb-icon" aria-label="收起节点库" title="收起节点库" @click="paletteOpen = false"><Fold /></button>
              </div>
              <input v-model="nodeSearch" class="txt" aria-label="搜索节点" type="search" placeholder="搜索节点" />
              <div class="wb-kinds">
                <div v-for="group in filteredGroups" :key="group.title">
                  <div class="wb-group">{{ group.title }}</div>
                  <button v-for="item in group.items" :key="item.kind" class="palette-item" :title="item.desc"
                    draggable="true" @dragstart="onPaletteDragStart($event, item.kind)" @click="addNodeAtCenter(item.kind)">
                    <NodeIcon :kind="item.kind" :size="22" />{{ item.label }}
                  </button>
                </div>
                <p v-if="!filteredGroups.length" class="empty">未找到节点</p>
              </div>
              <span class="wb-muted">点击或拖入白板添加</span>
            </aside>

            <div class="wb-board">
              <div ref="board" class="wb-canvas" @dragover.prevent @drop="onDrop">
                <VueFlow ref="canvas" v-model:nodes="nodes" v-model:edges="edges"
                  :node-types="nodeTypes" :default-edge-options="defaultEdgeOptions"
                  :min-zoom="0.1" :max-zoom="2" :delete-key-code="canvasDeleteKey"
                  @init="scheduleFit" @nodes-initialized="scheduleFit" @viewport-change="zoom = $event.zoom"
                  @connect="onConnect" @node-click="onNodeClick" @edge-click="onEdgeClick" @pane-click="onPaneClick">
                  <EdgeLabelRenderer v-if="firstStep">
                    <div class="wb-insert nodrag nopan" :style="{ left: firstStep.x + 'px', top: firstStep.y + 'px' }">
                      <el-dropdown trigger="click" :max-height="268" @command="insertFirstStep">
                        <button class="wb-link"><Plus />插入节点</button>
                        <template #dropdown>
                          <el-dropdown-menu>
                            <el-dropdown-item v-for="item in middleKinds" :key="item.kind" :command="item.kind">
                              <NodeIcon :kind="item.kind" :size="20" />&nbsp; {{ item.label }}
                            </el-dropdown-item>
                          </el-dropdown-menu>
                        </template>
                      </el-dropdown>
                    </div>
                  </EdgeLabelRenderer>
                </VueFlow>
                <button v-if="!paletteOpen" class="wb-link floating wb-expand" aria-label="展开节点库" @click="paletteOpen = true">
                  <Expand />节点库
                </button>
                <div v-if="!nodes.length" class="wb-empty">从节点库添加「开始」节点，开始编排</div>
                <div class="wb-zoom floating" role="group" aria-label="白板缩放">
                  <button class="wb-icon" aria-label="缩小" title="缩小" :disabled="zoom <= 0.1" @click="canvas?.zoomOut()"><Minus /></button>
                  <button class="wb-link num" aria-label="重置缩放" title="重置为 100%" @click="canvas?.zoomTo(1)">{{ Math.round(zoom * 100) }}%</button>
                  <button class="wb-icon" aria-label="放大" title="放大" :disabled="zoom >= 2" @click="canvas?.zoomIn()"><Plus /></button>
                  <button class="wb-icon" aria-label="适应画布" title="适应画布" @click="fitCanvas"><Aim /></button>
                </div>
                <div class="wb-log-tools floating">
                  <button v-if="nodes.some(n => n.data.status)" class="wb-icon" aria-label="清除运行状态" title="清除运行状态" @click="resetNodeStatus"><Brush /></button>
                  <button class="wb-link" :aria-expanded="logsOpen" @click="toggleLogs">
                    <Tickets />运行日志 <span v-if="runStreaming" class="wb-dot"></span><ArrowDown v-if="logsOpen" /><ArrowUp v-else />
                  </button>
                </div>
              </div>
              <div v-if="logsOpen" class="run-log" ref="runLogEl">
                <div v-if="!runLogs.length">试问或试运行后，可在这里查看各节点的执行情况。</div>
                <div v-for="(l, i) in runLogs" :key="i" :class="l.type === 'err' ? 'log-err' : l.type === 'delta' ? 'log-delta' : l.type === 'reasoning' ? 'log-reasoning' : l.type === 'warn' ? 'log-warn' : ''">{{ l.text }}</div>
              </div>
            </div>

            <div v-if="selectedNode || selectedEdge" :key="selectedId" class="wb-side">
              <div class="wb-inspector-head">
                <strong>{{ selectedNode ? '节点配置' : '连线配置' }}</strong>
                <button class="wb-icon" aria-label="关闭配置" title="关闭配置" @click="onPaneClick"><Close /></button>
              </div>
              <template v-if="selectedNode">
                <div class="field mb12">
                  <label>节点名称</label>
                  <input v-model="selectedNode.data.label" class="txt" placeholder="节点显示名称" />
                </div>
                <div class="field mb12">
                  <label>节点类型</label>
                  <select v-model="selectedNode.data.kind" @change="onKindChange">
                    <option v-for="opt in allKinds" :key="opt.kind" :value="opt.kind">{{ opt.label }}（{{ opt.kind }}）</option>
                  </select>
                </div>
                <div class="field mb12">
                  <label>节点 ID</label>
                  <input :value="selectedNode.id" class="txt mono" disabled />
                </div>

                <template v-if="selectedNode.data.kind === 'start' || selectedNode.data.kind === 'end' || selectedNode.data.kind === 'code' || selectedNode.data.kind === 'db'">
                  <div class="field mb12">
                    <label>说明</label>
                    <textarea v-model="selectedNode.data.config.description" class="txt" rows="4" placeholder="节点用途说明"></textarea>
                  </div>
                  <div v-if="selectedNode.data.kind === 'code' || selectedNode.data.kind === 'db'" class="field mb12">
                    <label>参数 / 语句（JSON 或文本）</label>
                    <textarea v-model="selectedNode.data.config.params" class="txt mono" rows="4" placeholder='{"key":"value"}'></textarea>
                  </div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'llm'">
                  <div class="field mb12">
                    <label>System Prompt</label>
                    <textarea v-model="selectedNode.data.config.systemPrompt" class="txt" rows="3" placeholder="系统角色设定"></textarea>
                  </div>
                  <div class="field mb12">
                    <label>User Prompt（支持 {{ inputVarLabel }} 等变量）</label>
                    <textarea v-model="selectedNode.data.config.userPrompt" class="txt" rows="4" placeholder="用户输入模板"></textarea>
                  </div>
                  <div class="field mb12">
                    <label>上下文装配（来自画布上游连线）</label>
                    <div style="border: 1px solid var(--border); border-radius: 6px; padding: 8px 10px; display: flex; flex-direction: column; gap: 6px">
                      <template v-if="llmContextSources(selectedNode).length">
                        <label
                          v-for="src in llmContextSources(selectedNode)"
                          :key="src.id"
                          style="display: flex; align-items: flex-start; gap: 6px; font-size: 12px; cursor: pointer"
                        >
                          <input
                            type="checkbox"
                            :checked="isContextSourceEnabled(selectedNode, src.id)"
                            @change="toggleContextSource(selectedNode, src.id, $event)"
                            style="margin-top: 2px"
                          />
                          <span>
                            <span style="font-weight: 500; color: var(--text)">{{ src.label }}（{{ src.id }}）</span>
                            <span class="muted"> · {{ src.kindLabel }}</span>
                            <div class="fs12 muted">{{ src.summary }}</div>
                          </span>
                        </label>
                      </template>
                      <div v-else class="fs12 muted">未检测到上游本体匹配 / 知识检索 / Skill 节点，请先在画布上连线</div>
                    </div>
                  </div>
                  <div v-if="managedModel" class="note">服务端统一使用 {{ managedModel }}，模型参数由服务端管理。预览时如需检索知识，将向硅基流动提交检索问题。</div>
                  <div v-else class="field mb12">
                    <label>模型（留空使用智能体绑定 / 全局默认）</label>
                    <select v-model="selectedNode.data.config.model" class="txt">
                      <option value="">默认（智能体绑定 / 全局配置）</option>
                      <option
                        v-if="selectedNode.data.config.model && !models.some((m) => m.name === selectedNode.data.config.model)"
                        :value="selectedNode.data.config.model"
                      >
                        {{ selectedNode.data.config.model }}（自定义）
                      </option>
                      <option v-for="m in models" :key="m.id" :value="m.name">{{ m.name }}（{{ m.provider || '模型' }}）</option>
                    </select>
                    <div class="fs12 muted" style="margin-top: 4px">实际解析到的模型与配置来源可在下方「预览最终 Prompt」中查看</div>
                  </div>
                  <div v-if="!managedModel" class="row mb12">
                    <div class="field grow">
                      <label>Temperature</label>
                      <input v-model="selectedNode.data.config.temperature" class="txt" placeholder="0.3" />
                    </div>
                    <div class="field grow">
                      <label>Max Tokens</label>
                      <input v-model="selectedNode.data.config.maxTokens" class="txt" placeholder="1024" />
                    </div>
                  </div>
                  <div class="row mb12" style="gap: 8px; align-items: center">
                    <button class="btn btn-sm btn-primary" @click="openPromptPreview">预览最终 Prompt</button>
                    <span class="fs12 muted">查看模型最终收到的 System / User 消息与模型解析信息</span>
                  </div>
                  <div class="field mb12">
                    <label>说明</label>
                    <input v-model="selectedNode.data.config.description" class="txt" />
                  </div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'kb'">
                  <div class="field mb12">
                    <label>检索语句模板</label>
                    <input v-model="selectedNode.data.config.query" class="txt" :placeholder="'{{question}}'" />
                  </div>
                  <div class="row mb12">
                    <div class="field grow">
                      <label>TopK</label>
                      <input v-model="selectedNode.data.config.topK" class="txt" placeholder="5" />
                    </div>
                    <div class="field grow">
                      <label>相似度阈值</label>
                      <input v-model="selectedNode.data.config.threshold" class="txt" placeholder="0.0" />
                    </div>
                  </div>
                  <div class="field mb12">
                    <label>指定知识库（可多选，不选默认使用智能体绑定的知识库/全部）</label>
                    <div style="max-height: 150px; overflow: auto; border: 1px solid var(--border); border-radius: 6px; padding: 6px 8px">
                      <label
                        v-for="s in kbSpaces"
                        :key="s.id"
                        :title="s.desc || s.description || ''"
                        style="display: flex; align-items: center; gap: 6px; font-size: 12px; padding: 2px 0; cursor: pointer"
                      >
                        <input type="checkbox" :value="s.id" v-model="selectedNode.data.config.spaceIds" />
                        {{ s.name }} <span class="muted">(ID {{ s.id }})</span>
                      </label>
                      <div v-if="!kbSpaces.length" class="fs12 muted">暂无知识库</div>
                    </div>
                    <div v-if="selectedNode.data.config.spaceIds?.length" class="fs12 muted" style="margin-top: 4px">
                      已选 {{ selectedNode.data.config.spaceIds.length }} 个知识库
                    </div>
                  </div>
                  <div class="field mb12">
                    <label>说明</label>
                    <input v-model="selectedNode.data.config.description" class="txt" />
                  </div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'ontology'">
                  <div class="field mb12">
                    <label>匹配方式</label>
                    <select v-model="selectedNode.data.config.mode" class="txt" @change="changeOntologyMode(selectedNode.data.config)">
                      <option value="match">动态本体检索（按本体对象与实例匹配）</option>
                      <option value="related">内置关联查询（项目、站点与设备，固定范围）</option>
                      <option value="sparql">自定义 SPARQL（只读）</option>
                    </select>
                  </div>
                  <template v-if="selectedNode.data.config.mode !== 'sparql'">
                    <div v-if="selectedNode.data.config.mode === 'related'" class="field mb12">
                      <label>关联查询范围</label>
                      <label v-for="item in relatedTypes" :key="item.code">
                        <input type="checkbox" v-model="selectedNode.data.config.objectTypes" :aria-label="item.name" :value="item.code" />
                        {{ item.name }} · {{ item.hint }}
                      </label>
                      <span class="wb-muted">{{ scopeWarning(selectedNode.data.config.objectTypes) }}</span>
                    </div>
                    <div v-else class="field mb12">
                      <label>本体对象类型（不选表示按问题自动匹配全部本体对象与实例）</label>
                      <div style="max-height: 150px; overflow: auto; border: 1px solid var(--border); border-radius: 6px; padding: 6px 8px">
                        <label
                          v-for="o in ontologyObjects"
                          :key="o.code"
                          style="display: flex; align-items: center; gap: 6px; font-size: 12px; padding: 2px 0; cursor: pointer"
                        >
                          <input type="checkbox" :value="o.code" v-model="selectedNode.data.config.objectTypes" />
                          {{ o.name || o.code }} <span class="muted">({{ o.code }})</span>
                        </label>
                        <div v-if="!ontologyObjects.length" class="fs12 muted">暂无本体对象类型</div>
                      </div>
                      <div class="fs12 muted">列表实时读取本体对象维护：新建对象类型后此处可直接勾选；不勾选时自动在全部本体对象中识别。勾选后若问题没有命中具体编码，也会按所选类型返回实例列表与总数量。</div>
                    </div>
                    <div class="field mb12">
                      <label>检索问题模板（用于匹配本体对象、实例及其关联关系）</label>
                      <input v-model="selectedNode.data.config.keyword" class="txt" placeholder="{{question}}" />
                      <div class="fs12 muted" v-pre>支持模板变量，如 {{question}}、{{a1.question}}；留空默认取 {{question}}。会从问题中提取编号与业务词，命中实例后自动带入其关联实例与关系。</div>
                    </div>
                    <div class="field mb12">
                      <label>返回条数（1~50）</label>
                      <input v-model.number="selectedNode.data.config.limit" class="txt" type="number" min="1" max="50" />
                    </div>
                  </template>
                  <template v-else>
                    <div class="field mb12">
                      <label>SPARQL 查询（只读）</label>
                      <textarea v-model="selectedNode.data.config.sparql" class="txt mono" rows="6" placeholder="SELECT ?s ?p ?o WHERE { ... }"></textarea>
                    </div>
                  </template>
                  <div class="field mb12">
                    <label>说明</label>
                    <input v-model="selectedNode.data.config.description" class="txt" />
                  </div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'agent_auto'">
                  <div class="field mb12">
                    <label>系统提示词</label>
                    <textarea v-model="selectedNode.data.config.systemPrompt" class="txt" rows="4" placeholder="自主智能体角色、工具使用与输出约束"></textarea>
                  </div>
                  <div class="field mb12">
                    <label>用户提示词</label>
                    <textarea v-model="selectedNode.data.config.userPrompt" class="txt" rows="3" placeholder="{{question}}"></textarea>
                  </div>
                  <div class="field mb12">
                    <label>绑定 Skills（可选，可多选，留空不使用 Skill）</label>
                    <div style="max-height: 150px; overflow: auto; border: 1px solid var(--border); border-radius: 6px; padding: 6px 8px">
                      <label
                        v-for="s in skills"
                        :key="s.id"
                        :title="s.trigger ? '触发条件：' + s.trigger : ''"
                        style="display: flex; align-items: center; gap: 6px; font-size: 12px; padding: 2px 0; cursor: pointer"
                      >
                        <input type="checkbox" :value="s.id" v-model="selectedNode.data.config.skillIds" />
                        {{ s.name }} <span class="muted">（{{ s.on ? '已启用' : '已停用' }}）</span>
                      </label>
                      <div v-if="!skills.length" class="fs12 muted">暂无 Skill，请先在「工具与模型 → Skills」中创建</div>
                    </div>
                  </div>
                  <div v-if="!managedModel" class="field mb12">
                    <label>限定工具（可选，逗号分隔，留空使用智能体绑定工具）</label>
                    <input v-model="selectedNode.data.config.tools" class="txt" placeholder="如 kb_search, ontology_query, create_workorder" />
                  </div>
                  <div v-if="!managedModel" class="field mb12">
                    <label>模型（可选，留空使用智能体绑定模型）</label>
                    <input v-model="selectedNode.data.config.model" class="txt" placeholder="如 deepseek-chat / qwen-max" />
                  </div>
                  <div v-if="managedModel" class="note">本节点使用 {{ managedModel }}，按角色、技能和已审核的知识片段回答问题。不会调用自定义 MCP 服务或创建工单。</div>
                  <div v-else class="note" style="margin-top: 0">该节点会像业务智能体一样自主进行 Function Calling：可调用内置工具、智能体绑定的 MCP 服务工具，并自动匹配 Skills。</div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'skill'">
                  <div class="field mb12">
                    <label>绑定 Skills（可多选，仅匹配并注入勾选的 Skill）</label>
                    <div style="max-height: 180px; overflow: auto; border: 1px solid var(--border); border-radius: 6px; padding: 6px 8px">
                      <label
                        v-for="s in skills"
                        :key="s.id"
                        :title="s.trigger ? '触发条件：' + s.trigger : ''"
                        style="display: flex; align-items: center; gap: 6px; font-size: 12px; padding: 2px 0; cursor: pointer"
                      >
                        <input type="checkbox" :value="s.id" v-model="selectedNode.data.config.skillIds" />
                        {{ s.name }}
                        <span class="muted">（{{ s.on ? '已启用' : '已停用' }}）</span>
                        <span v-if="s.trigger" class="muted" style="overflow: hidden; text-overflow: ellipsis; white-space: nowrap">触发：{{ s.trigger }}</span>
                      </label>
                      <div v-if="!skills.length" class="fs12 muted">暂无 Skill，请先在「工具与模型 → Skills」中创建</div>
                    </div>
                    <div class="fs12 muted" style="margin-top: 4px">
                      仅使用此处勾选的 Skill 定义，不会自动引入全局 Skills；未勾选则不注入 Skills。
                    </div>
                  </div>
                  <div class="field mb12">
                    <label>补充 Prompt（可选）</label>
                    <textarea v-model="selectedNode.data.config.prompt" class="txt" rows="4" placeholder="在命中 Skill 提示词基础上追加约束"></textarea>
                  </div>
                  <div class="note" style="margin-top: 0">勾选的 Skills 会按触发条件匹配问题，命中后将提示词注入下游 LLM 节点；未命中时不会注入。</div>
                  <div class="field mb12">
                    <label>说明</label>
                    <input v-model="selectedNode.data.config.description" class="txt" />
                  </div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'tool'">
                  <div class="field mb12">
                    <label>工具名称</label>
                    <select v-model="selectedNode.data.config.tool">
                      <option value="create_workorder">create_workorder（创建工单）</option>
                      <option value="kb_search">kb_search（知识检索）</option>
                      <option value="ontology_query">ontology_query（本体查询）</option>
                      <option value="mcp">mcp（调用 MCP 服务）</option>
                      <option value="custom_tool">custom_tool（自定义工具）</option>
                      <!-- 自建 HTTP 工具（P1-01/T22）：来自「工具与模型 → 工具」中启用且类型为 HTTP 的配置 -->
                      <optgroup v-if="customTools.length" label="自建工具（HTTP 接口）">
                        <option v-for="t in customTools" :key="t.id" :value="'tool:' + t.id">{{ t.name }}（{{ t.method }} {{ t.endpoint }}）</option>
                      </optgroup>
                    </select>
                    <div v-if="!customTools.length" class="fs12 muted" style="margin-top: 4px">暂无自建 HTTP 工具，请先到「工具与模型 → 工具」新增并启用</div>
                  </div>
                  <!-- 自建工具参数：以 JSON 传入，支持模板变量 -->
                  <div v-if="String(selectedNode.data.config.tool || '').startsWith('tool:')" class="field mb12">
                    <label>调用参数（JSON，可选；支持 <span v-pre>{{变量}}</span> 模板）</label>
                    <textarea v-model="selectedNode.data.config.params" class="txt mono input-sm" rows="2" placeholder='{"deviceId":"D-001"}'></textarea>
                  </div>
                  <template v-if="selectedNode.data.config.tool === 'mcp'">
                    <div class="field mb12">
                      <label>MCP 服务名称（留空使用第一个已连接服务）</label>
                      <input v-model="selectedNode.data.config.mcpServer" class="txt" placeholder="如 能源运维 MCP" />
                    </div>
                    <div class="field mb12">
                      <label>MCP 工具名称</label>
                      <input v-model="selectedNode.data.config.mcpTool" class="txt" placeholder="如 query_device_alarms" />
                    </div>
                  </template>
                  <div class="field mb12">
                    <label>工单优先级</label>
                    <select v-model="selectedNode.data.config.priority">
                      <option value="高">高</option>
                      <option value="中">中</option>
                      <option value="低">低</option>
                    </select>
                  </div>
                  <div class="field mb12">
                    <label>指派处理人</label>
                    <input v-model="selectedNode.data.config.assignee" class="txt" placeholder="如 工程师甲" />
                  </div>
                  <div class="field mb12">
                    <label>说明</label>
                    <input v-model="selectedNode.data.config.description" class="txt" />
                  </div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'condition'">
                  <div class="mini-title">条件分支</div>
                  <div v-for="(b, i) in selectedNode.data.config.branches" :key="i" class="card mb12" style="box-shadow: none; padding: 9px 10px">
                    <div class="row-between mb12" style="margin-bottom: 6px">
                      <span class="fs12 muted">分支 {{ i + 1 }}</span>
                      <button class="btn btn-xs btn-danger" @click="selectedNode.data.config.branches.splice(i, 1)">删除</button>
                    </div>
                    <div class="field mb12" style="margin-bottom: 6px">
                      <label>条件表达式</label>
                      <input v-model="b.condition" class="txt input-sm mono" placeholder="如 severity in [严重, 重要]" />
                    </div>
                    <div class="field">
                      <label>跳转目标</label>
                      <select v-model="b.target" class="input-sm">
                        <option value="">请选择目标节点</option>
                        <option v-for="n in nodes" :key="n.id" :value="n.id">{{ n.data.label }}（{{ n.id }}）</option>
                      </select>
                    </div>
                  </div>
                  <button class="btn btn-sm btn-ghost mb12" @click="selectedNode.data.config.branches.push({ condition: '', target: '' })">＋ 添加分支</button>
                  <div class="field mb12">
                    <label>默认跳转目标（条件均不满足）</label>
                    <select v-model="selectedNode.data.config.defaultTarget">
                      <option value="">请选择默认目标</option>
                      <option v-for="n in nodes" :key="n.id" :value="n.id">{{ n.data.label }}（{{ n.id }}）</option>
                    </select>
                  </div>
                  <div class="field mb12">
                    <label>说明</label>
                    <input v-model="selectedNode.data.config.description" class="txt" />
                  </div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'human'">
                  <div class="field mb12">
                    <label>审核提示语</label>
                    <textarea v-model="selectedNode.data.config.message" class="txt" rows="4" placeholder="请审核工作流执行结果，通过后继续执行"></textarea>
                  </div>
                  <div class="note" style="margin-top: 0">流程运行到人工审核节点时会挂起并生成待审核记录，在「人工审核」页通过或驳回后，通过 thread_id 从检查点恢复继续执行。</div>
                </template>

                <template v-else-if="selectedNode.data.kind === 'http'">
                  <div class="field mb12">
                    <label>请求方法</label>
                    <select v-model="selectedNode.data.config.method">
                      <option value="GET">GET</option>
                      <option value="POST">POST</option>
                      <option value="PUT">PUT</option>
                    </select>
                  </div>
                  <div class="field mb12">
                    <label>URL</label>
                    <input v-model="selectedNode.data.config.url" class="txt mono" placeholder="https://..." />
                  </div>
                  <div class="field mb12">
                    <label>Headers（JSON）</label>
                    <textarea v-model="selectedNode.data.config.headersText" class="txt mono" rows="3" placeholder='{"Content-Type":"application/json"}'></textarea>
                  </div>
                  <div class="field mb12">
                    <label>说明</label>
                    <input v-model="selectedNode.data.config.description" class="txt" />
                  </div>
                </template>

                <!-- 容错配置：失败重试次数、失败后跳转节点（仅非开始/结束节点可见） -->
                <template v-if="selectedNode.data.kind !== 'start' && selectedNode.data.kind !== 'end'">
                  <div class="divider"></div>
                  <div class="mini-title">容错与失败分支</div>
                  <div class="field mb12">
                    <label>失败重试次数</label>
                    <input v-model.number="selectedNode.data.config.retry" type="number" min="0" max="5" class="txt" placeholder="0" />
                  </div>
                  <div class="field mb12">
                    <label>失败后跳转节点（可选）</label>
                    <select v-model="selectedNode.data.config.onErrorTarget" class="input-sm">
                      <option value="">失败即终止流程</option>
                      <option v-for="n in nodes.filter((x) => x.id !== selectedNode.id)" :key="n.id" :value="n.id">{{ n.data.label }}（{{ n.id }}）</option>
                    </select>
                  </div>
                </template>
                <div class="divider"></div>
                <button class="btn btn-sm btn-danger w100" :disabled="locked" aria-keyshortcuts="Delete Backspace" title="Delete / Backspace" @click="removeSelectedNode">删除节点</button>
              </template>

              <!-- 连线配置：展示连线 ID、起点/终点节点，支持删除连线 -->
              <template v-else-if="selectedEdge">
                <div class="kv-grid mb12">
                  <div class="k">连线 ID</div>
                  <div class="v mono fs12">{{ selectedEdge.id }}</div>
                  <div class="k">起点节点</div>
                  <div class="v">{{ nodeLabelById(selectedEdge.source) }}</div>
                  <div class="k">终点节点</div>
                  <div class="v">{{ nodeLabelById(selectedEdge.target) }}</div>
                </div>
                <div class="note" style="margin-top: 0">连线表示节点执行顺序；条件节点通过分支配置决定实际跳转目标，条件分支的默认连线可不配置。</div>
                <div class="divider"></div>
                <button class="btn btn-sm btn-danger w100" :disabled="locked" aria-keyshortcuts="Delete Backspace" title="Delete / Backspace" @click="removeSelectedEdge">删除连线</button>
              </template>
            </div>
          </div>
          <footer class="wb-foot">
            <span class="num">{{ nodes.length }} 个节点 · {{ edges.length }} 条连线</span>
            <ManagedNotice :model="managedModel" scene="workflow" />
            <span v-if="!managedModel">从节点右侧圆点拖到下一个节点的左侧圆点即可连线</span>
          </footer>
        </template>

        <!-- 运行记录：按工作流筛选运行历史，支持查看运行详情（节点耗时图、输入输出、节点执行明细） -->
        <template v-if="visibleTab === 'runs'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span v-if="stats.runs" class="wb-muted">累计运行 {{ stats.runs }} 次 · 成功 {{ stats.success ?? 0 }} 次</span>
            <label>工作流</label>
            <select v-model="runFilterDefId" style="width: 220px" @change="loadRuns">
              <option value="">全部工作流</option>
              <option v-for="d in defs" :key="d.id" :value="String(d.id)">{{ d.name }}</option>
            </select>
            <span style="flex: 1"></span>
            <button class="btn btn-sm" @click="loadRuns">刷新运行记录</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>运行编号</th>
                  <th>工作流</th>
                  <th>状态</th>
                  <th>触发方式</th>
                  <th>耗时</th>
                  <th>开始时间</th>
                  <th>结束时间</th>
                  <th>错误信息</th>
                  <th style="width: 90px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in runs" :key="r.id" :class="{ selected: selectedRunDetail && selectedRunDetail.run.id === r.id }">
                  <td class="mono fs12 bold" style="color: var(--text)">{{ r.runCode }}</td>
                  <td>{{ defName(r.defId) }}</td>
                  <td><span class="tag" :class="runStatusClass(r.status)">{{ r.status }}</span></td>
                  <td>{{ r.triggerType }}</td>
                  <td>{{ r.elapsed }}</td>
                  <td class="fs12">{{ r.startedAt || '—' }}</td>
                  <td class="fs12">{{ r.finishedAt || '—' }}</td>
                  <td class="fs12" style="max-width: 180px">{{ r.errorMsg || '—' }}</td>
                  <td><button class="btn btn-xs btn-ghost" @click="loadRunDetail(r.id)">详情</button></td>
                </tr>
                <tr v-if="!runs.length">
                  <td colspan="9"><div class="empty">暂无运行记录</div></td>
                </tr>
              </tbody>
            </table>
          </div>

          <!-- 运行详情：状态标签、关联审核记录、节点耗时柱状图、输入/输出 JSON、节点执行明细表 -->
          <div v-if="selectedRunDetail" class="card mt14" style="box-shadow: none">
            <div class="card-title">
              <span>运行详情 · <span class="mono">{{ selectedRunDetail.run.runCode }}</span></span>
              <span class="sub">线程 {{ selectedRunDetail.run.threadId }} · 耗时 {{ selectedRunDetail.run.elapsed }}</span>
            </div>
            <div class="row wrap mb12">
              <span class="tag" :class="runStatusClass(selectedRunDetail.run.status)">{{ selectedRunDetail.run.status }}</span>
              <span class="tag gray">触发：{{ selectedRunDetail.run.triggerType }}</span>
              <span class="tag gray">输入 {{ selectedRunDetail.run.inputCount ?? '—' }} 条</span>
              <span class="tag gray">输出 {{ selectedRunDetail.run.outputCount ?? '—' }} 条</span>
              <span v-for="a in selectedRunDetail.approvals || []" :key="a.id" class="tag" :class="a.status === '待审核' ? 'yellow' : a.status === '已通过' ? 'green' : 'red'">
                审核 {{ a.nodeLabel || a.nodeId }}：{{ a.status }}
              </span>
            </div>
            <div class="grid g2">
              <div>
                <div class="mini-title">节点耗时分布（ms）</div>
                <ChartBox v-if="(selectedRunDetail.nodeRuns || []).length" :option="nodeChartOption" height="230px" />
                <div v-else class="empty">暂无节点执行明细</div>
              </div>
              <div>
                <div class="mini-title">输入 / 输出</div>
                <div class="grid g2">
                  <div>
                    <div class="fs12 muted mb12">输入 JSON</div>
                    <pre class="code-block" style="max-height: 200px">{{ pretty(selectedRunDetail.input) }}</pre>
                  </div>
                  <div>
                    <div class="fs12 muted mb12">输出 JSON</div>
                    <pre class="code-block" style="max-height: 200px">{{ pretty(selectedRunDetail.output) }}</pre>
                  </div>
                </div>
              </div>
            </div>
            <div class="divider"></div>
            <div class="mini-title">节点执行明细</div>
            <div class="table-wrap">
              <table>
                <thead>
                  <tr>
                    <th>节点</th>
                    <th>类型</th>
                    <th>状态</th>
                    <th>耗时(ms)</th>
                    <th>输入/输出数</th>
                    <th>输出摘要</th>
                    <th>错误</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="n in selectedRunDetail.nodeRuns || []" :key="n.id">
                    <td class="bold" style="color: var(--text)">{{ n.nodeLabel || n.nodeId }}</td>
                    <td><span class="tag">{{ n.nodeType }}</span></td>
                    <td><span class="tag" :class="n.status === 'failed' ? 'red' : 'green'">{{ n.status }}</span></td>
                    <td class="num">{{ n.elapsedMs ?? 0 }}</td>
                    <td>{{ n.inputCount ?? '—' }} / {{ n.outputCount ?? '—' }}</td>
                    <td class="mono fs12" style="max-width: 280px; word-break: break-all">{{ JSON.stringify(n.output || {}).slice(0, 180) }}</td>
                    <td class="fs12" style="color: var(--red)">{{ n.errorMsg || '' }}</td>
                  </tr>
                  <tr v-if="!(selectedRunDetail.nodeRuns || []).length">
                    <td colspan="7"><div class="empty">暂无节点执行记录</div></td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </template>

        <!-- 人工审核：按状态筛选审核待办，通过/驳回后通过 thread_id 从检查点恢复工作流执行 -->
        <template v-if="visibleTab === 'approvals'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <label>审核状态</label>
            <select v-model="approvalStatusFilter" style="width: 140px" @change="loadApprovals">
              <option value="">全部</option>
              <option value="待审核">待审核</option>
              <option value="已通过">已通过</option>
              <option value="已驳回">已驳回</option>
            </select>
            <span style="flex: 1"></span>
            <span class="chip">待审核 {{ approvals.filter((a) => a.status === '待审核').length }}</span>
            <button class="btn btn-sm" @click="loadApprovals">刷新</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>审核 ID</th>
                  <th>运行编号</th>
                  <th>审核节点</th>
                  <th>提示信息</th>
                  <th>状态</th>
                  <th>审核人</th>
                  <th>审核意见</th>
                  <th>创建时间</th>
                  <th style="width: 150px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="a in approvals" :key="a.id">
                  <td class="mono">{{ a.id }}</td>
                  <td class="mono fs12">{{ a.runCode }}</td>
                  <td>{{ a.nodeLabel || a.nodeId }} <span class="muted fs12">（{{ a.nodeId }}）</span></td>
                  <td style="max-width: 260px">{{ a.message || '—' }}</td>
                  <td>
                    <span class="tag" :class="a.status === '待审核' ? 'yellow' : a.status === '已通过' ? 'green' : 'red'">{{ a.status }}</span>
                  </td>
                  <td>{{ a.reviewer || '—' }}</td>
                  <td style="max-width: 160px">{{ a.comment || '—' }}</td>
                  <td class="fs12">{{ a.createdAt || '—' }}</td>
                  <td>
                    <div v-if="a.status === '待审核'" class="actions">
                      <button class="btn btn-xs btn-primary" :disabled="!!streamingTarget" @click="handleApproval(a, true)">通过</button>
                      <button class="btn btn-xs btn-danger" :disabled="!!streamingTarget" @click="handleApproval(a, false)">驳回</button>
                    </div>
                    <span v-else class="muted fs12">{{ a.decidedAt || '已处理' }}</span>
                  </td>
                </tr>
                <tr v-if="!approvals.length">
                  <td colspan="9"><div class="empty">暂无人工审核记录</div></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="note">通过后系统使用相同 thread_id 从 LangGraph 检查点恢复执行，继续运行后续节点；驳回则终止流程并将运行状态标记为「已驳回」。</div>
        </template>

        <!-- 工具与模型：四宫格管理 工具 / MCP 服务 / Skills / 模型配置 -->
        <template v-if="visibleTab === 'meta'">
          <div class="grid g2">
            <!-- 工具管理：列表展示、启停切换、新增/编辑弹窗、删除 -->
            <div class="card" style="box-shadow: none">
              <div class="card-title">
                <span>工具（{{ tools.length }}）</span>
                <button class="btn btn-sm btn-primary" @click="openToolModal()">＋ 新增工具</button>
              </div>
              <div class="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>工具名称</th>
                      <th>分类</th>
                      <th>连接</th>
                      <th>权限 / 配额</th>
                      <th>状态</th>
                      <th style="width: 130px">操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="t in tools" :key="t.id">
                      <td class="bold" style="color: var(--text)">
                        {{ t.name }}
                        <span v-if="t.toolType === 'HTTP'" class="tag cyan" style="margin-left: 4px">HTTP</span>
                      </td>
                      <td><span class="tag">{{ t.cat }}</span></td>
                      <td class="fs12">{{ t.toolType === 'HTTP' ? `${t.method} ${t.endpoint}` : (t.conn || '—') }}</td>
                      <td class="fs12">{{ t.perms }} · {{ t.limit || '—' }}</td>
                      <td><button class="btn btn-xs" :class="t.on ? 'btn-green' : ''" @click="toggleTool(t)">{{ t.on ? '已启用' : '已停用' }}</button></td>
                      <td>
                        <div class="actions">
                          <button class="btn btn-xs" @click="openToolModal(t)">编辑</button>
                          <button class="btn btn-xs btn-danger" @click="removeTool(t)">删</button>
                        </div>
                      </td>
                    </tr>
                    <tr v-if="!tools.length"><td colspan="6"><div class="empty">暂无工具</div></td></tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- MCP 服务管理：传输方式/Endpoint/暴露工具、连接测试、新增/编辑/删除 -->
            <div class="card" style="box-shadow: none">
              <div class="card-title">
                <span>MCP 服务（{{ mcps.length }}）</span>
                <button class="btn btn-sm btn-primary" @click="openMcpModal()">＋ 新增 MCP</button>
              </div>
              <div class="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>名称</th>
                      <th>传输 / Endpoint</th>
                      <th>工具</th>
                      <th>状态</th>
                      <th style="width: 160px">操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="m in mcps" :key="m.id">
                      <td class="bold" style="color: var(--text)">{{ m.name }}</td>
                      <td class="fs12"><span class="tag">{{ m.trans }}</span> <span class="mono">{{ m.endpoint }}</span></td>
                      <td class="fs12" :title="m.lastMessage || ''">{{ m.tools || '—' }}</td>
                      <td><span class="tag" :class="m.status === 'connected' ? 'green' : 'gray'" :title="m.lastMessage || ''">{{ m.status === 'connected' ? '已连接' : '未连接' }}</span></td>
                      <td>
                        <div class="actions">
                          <button v-if="!managedModel" class="btn btn-xs btn-ghost" :disabled="testingId === 'mcp-' + m.id" @click="testMcp(m)">测试</button>
                          <button class="btn btn-xs" @click="openMcpModal(m)">编辑</button>
                          <button class="btn btn-xs btn-danger" @click="removeMcp(m)">删</button>
                        </div>
                      </td>
                    </tr>
                    <tr v-if="!mcps.length"><td colspan="5"><div class="empty">暂无 MCP 服务</div></td></tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- Skills 管理：触发条件、关联工具、启停切换、新增/编辑/删除 -->
            <div class="card" style="box-shadow: none">
              <div class="card-title">
                <span>Skills（{{ skills.length }}）</span>
                <div class="row" style="gap: 8px">
                  <button class="btn btn-sm" @click="openSkillTest()">测试匹配</button>
                  <button class="btn btn-sm btn-primary" @click="openSkillModal()">＋ 新增 Skill</button>
                </div>
              </div>
              <div class="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>名称</th>
                      <th>触发条件</th>
                      <th>关联工具</th>
                      <th>优先级/阈值</th>
                      <th>状态</th>
                      <th style="width: 130px">操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="s in skills" :key="s.id">
                      <td class="bold" style="color: var(--text)">{{ s.name }}</td>
                      <td class="fs12">{{ s.trigger || '—' }}</td>
                      <td class="fs12">{{ s.tools || '—' }}</td>
                      <td class="fs12">P{{ s.priority ?? 0 }} / 阈值 {{ s.minScore ?? '默认' }}</td>
                      <td><button class="btn btn-xs" :class="s.on ? 'btn-green' : ''" @click="toggleSkill(s)">{{ s.on ? '已启用' : '已停用' }}</button></td>
                      <td>
                        <div class="actions">
                          <button class="btn btn-xs" @click="openSkillModal(s)">编辑</button>
                          <button class="btn btn-xs btn-danger" @click="removeSkill(s)">删</button>
                        </div>
                      </td>
                    </tr>
                    <tr v-if="!skills.length"><td colspan="6"><div class="empty">暂无 Skill</div></td></tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- 模型配置：模型名称、角色、提供方/Endpoint、参数展示、测试、新增/编辑/删除 -->
            <div class="card" style="box-shadow: none">
              <div class="card-title">
                <span>{{ managedModel ? '模型配置示例' : '模型配置' }}（{{ models.length }}）</span>
                <button class="btn btn-sm btn-primary" @click="openModelModal()">＋ 接入模型</button>
              </div>
              <div v-if="managedModel" class="note">平台对话统一使用 MiniMax 的 {{ managedModel }}，向量检索使用 BAAI/bge-m3。下方配置仅用于演示，不会发起自定义连接。请勿填写真实密钥。</div>
              <div class="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>模型名称</th>
                      <th>角色</th>
                      <th>提供方 / Endpoint</th>
                      <th>参数</th>
                      <th style="width: 160px">操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="m in models" :key="m.id">
                      <td class="bold" style="color: var(--text)">{{ m.name }}<div class="fs12 muted">{{ m.desc }}</div></td>
                      <td><span class="tag" :class="m.role === '默认' ? 'green' : 'blue'">{{ m.role }}</span></td>
                      <td class="fs12">{{ m.provider }}<div class="mono muted">{{ m.endpoint }}</div></td>
                      <td class="fs12">T={{ m.temp }} · {{ m.ctx }}</td>
                      <td>
                        <div class="actions">
                          <button v-if="!managedModel" class="btn btn-xs btn-ghost" :disabled="testingId === 'model-' + m.id" @click="testModel(m)">测试</button>
                          <button class="btn btn-xs" @click="openModelModal(m)">编辑</button>
                          <button class="btn btn-xs btn-danger" @click="removeModel(m)">删</button>
                        </div>
                      </td>
                    </tr>
                    <tr v-if="!models.length"><td colspan="5"><div class="empty">{{ managedModel ? '暂无自定义示例' : '暂无模型配置' }}</div></td></tr>
                  </tbody>
                </table>
              </div>
              <div v-if="!managedModel" class="note">默认模型由 ai-service 环境变量 LLM_* 决定；此处模型配置用于平台展示与业务智能体选择，测试为 PoC 模拟探测。</div>
            </div>
          </div>
        </template>
      </div>
    </section>

    <Modal v-model="newDefModal" title="新建工作流">
      <label class="field mb12">工作流名称
        <input v-model="newDefForm.name" class="txt" maxlength="100" placeholder="输入工作流名称" @keydown.enter.prevent="!$event.isComposing && submitNewDef()" />
      </label>
      <label class="field">说明
        <textarea v-model="newDefForm.desc" class="txt" rows="2" placeholder="工作流用途与触发场景"></textarea>
      </label>
      <p class="wb-muted mt12">创建后进入编排白板，可在开始和结束节点之间插入处理步骤。</p>
      <template #footer>
        <button class="btn" @click="newDefModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy || !newDefForm.name.trim()" @click="submitNewDef">创建</button>
      </template>
    </Modal>

    <Modal v-model="detailsOpen" title="编辑工作流信息">
      <p class="wb-muted mb12">编号 {{ currentDefCode }} · {{ currentStatus }}</p>
      <label class="field mb12">工作流名称
        <input v-model="details.name" class="txt" maxlength="100" />
      </label>
      <label class="field">说明
        <textarea v-model="details.desc" class="txt" rows="2"></textarea>
      </label>
      <template #footer>
        <button class="btn" @click="detailsOpen = false">取消</button>
        <button class="btn btn-primary" :disabled="!details.name.trim()" @click="applyDetails">应用到草稿</button>
      </template>
    </Modal>

    <Modal v-model="publishOpen" title="发布工作流">
      <div class="wb-options">
        <button :class="{ chosen: publish.action !== 'none' }" @click="publish.action = references.length && publish.target !== null ? 'update' : 'create'">
          <b>发布为智能体</b><span>新建或更新指定的对话入口</span>
        </button>
        <button :class="{ chosen: publish.action === 'none' }" @click="publish.action = 'none'">
          <b>仅发布工作流</b><span>保留所有智能体当前的版本</span>
        </button>
      </div>
      <label v-if="publish.action !== 'none' && references.length" class="field mb12">目标智能体
        <select v-model="publish.target" @change="publish.action = publish.target ? 'update' : 'create'">
          <option v-if="references.length > 1" value="" disabled>请选择要更新的智能体</option>
          <option v-for="a in references" :key="a.id" :value="a.id">{{ a.name }} · {{ a.workflowVersion }} · {{ a.status }}</option>
          <option :value="null">＋ 新建智能体</option>
        </select>
      </label>
      <label v-if="publish.action === 'create'" class="field mb12">智能体名称
        <input v-model="publish.name" class="txt" maxlength="100" placeholder="输入智能体名称" />
      </label>
      <p class="wb-confirm">
        将保存并校验「{{ currentDefName }}」，发布{{ versions.length ? '新版本（当前 ' + versions[0].version + '）' : '首个版本' }}。
        <template v-if="publish.action === 'update'">只更新选中智能体的引用版本，保留其名称、启停状态和历史对话。</template>
      </p>
      <template #footer>
        <button class="btn" :disabled="busy" @click="publishOpen = false">取消</button>
        <button class="btn btn-primary" :disabled="locked || (publish.action === 'update' && !publish.target) || (publish.action === 'create' && !publish.name.trim())" @click="publishCurrent">确认发布</button>
      </template>
    </Modal>

    <TrialDrawer v-model="trialOpen" v-model:draft="question" :title="currentDefName" :busy="runStreaming"
      :turns="turns" :model="managedModel" @send="sendQuestion" @stop="stopTrial"
      @reset="resetTrial" @advanced="openRunModal" />

    <!-- 校验结果弹窗：展示图定义校验是否通过及错误列表 -->
    <Modal v-model="validateModal" title="图定义校验结果" width="wide">
      <div v-if="validateResult">
        <div class="row mb12">
          <span class="tag" :class="validateResult.valid ? 'green' : 'red'">{{ validateResult.valid ? '校验通过' : '校验未通过' }}</span>
          <span class="muted fs12">共 {{ (validateResult.errors || []).length }} 项问题</span>
        </div>
        <div v-if="(validateResult.errors || []).length">
          <div v-for="(e, i) in validateResult.errors" :key="i" class="list-row">
            <span class="tag red">错误 {{ i + 1 }}</span>
            <span>{{ e }}</span>
          </div>
        </div>
        <div v-else class="empty">图结构完整：存在唯一开始节点、结束节点，所有节点均从开始节点可达，条件分支目标有效。</div>
      </div>
      <template #footer>
        <button class="btn btn-primary" @click="validateModal = false">知道了</button>
      </template>
    </Modal>

    <!-- 版本历史弹窗：展示已发布版本列表，支持将历史版本图定义载入画布（不保存） -->
    <Modal v-model="versionsModal" title="版本历史" width="wide">
      <div v-if="versions.length">
        <div v-for="v in versions" :key="v.id" class="list-row">
          <span class="tag green">{{ v.version }}</span>
          <div class="grow">
            <div class="bold">{{ v.note || '发布版本' }}</div>
            <div class="fs12 muted">{{ v.publishedAt || '' }} · {{ v.status }}</div>
          </div>
          <button class="btn btn-xs" @click="loadVersionGraph(v)">载入画布</button>
        </div>
      </div>
      <div v-else class="empty">尚未发布任何版本</div>
      <template #footer>
        <button class="btn" @click="versionsModal = false">关闭</button>
      </template>
    </Modal>

    <!-- 试运行弹窗：输入 JSON 运行参数，提交后按当前画布定义执行并流式返回日志 -->
    <Modal v-model="runModal" title="试运行工作流" width="wide">
      <div class="field mb12">
        <label>运行输入（JSON 对象）</label>
        <textarea v-model="runInputsText" class="txt mono" rows="7" spellcheck="false"></textarea>
        <span class="hint">常用变量：question（问题/告警描述）、severity（严重级别）、siteId、month 等；节点模板可通过 {{ inputVarLabel }} 或变量名引用。</span>
      </div>
      <ManagedNotice v-if="managedModel" :model="managedModel" scene="workflow" />
      <div v-else class="note">试运行会按当前画布定义执行，不要求先发布。请确认已为大模型和知识检索节点配置相应服务。</div>
      <template #footer>
        <button class="btn" @click="runModal = false">取消</button>
        <button class="btn btn-primary" :disabled="runStreaming || managedModel === null" @click="startRun">开始运行</button>
      </template>
    </Modal>

    <!-- 人工审核恢复执行日志弹窗：展示审核通过/驳回后从检查点恢复执行的 SSE 实时日志 -->
    <Modal v-model="resumeModal" :title="`人工审核执行 · ${selectedApproval?.runCode || ''}`" width="xwide">
      <div v-if="selectedApproval" class="row wrap mb12">
        <span class="tag" :class="selectedApproval.status === '待审核' ? 'yellow' : selectedApproval.status === '已通过' ? 'green' : 'red'">{{ selectedApproval.status }}</span>
        <span class="muted fs12">节点：{{ selectedApproval.nodeLabel || selectedApproval.nodeId }}</span>
        <span v-if="resumeStreaming" class="tag blue">恢复执行中...</span>
      </div>
      <div class="run-log" style="max-height: 320px; margin-top: 0">
        <div v-if="!resumeLogs.length" class="muted">正在提交审核决定并恢复工作流执行...</div>
        <div v-for="(l, i) in resumeLogs" :key="i" :class="l.type === 'err' ? 'log-err' : l.type === 'delta' ? 'log-delta' : l.type === 'warn' ? 'log-warn' : ''">{{ l.text }}</div>
      </div>
      <template #footer>
        <button class="btn" :disabled="resumeStreaming" @click="resumeModal = false">关闭</button>
      </template>
    </Modal>

    <!-- 工具弹窗：新增/编辑工具；支持「内置登记」与「HTTP 接口」两种类型，
         HTTP 类型可被工作流 tool 节点与智能体 Function Calling 真实调用（P1-01 / T10） -->
    <Modal v-model="toolModal" :title="toolForm.id ? '编辑工具' : '新增工具'" width="wide">
      <div class="form-grid">
        <div class="field"><label>工具名称 *</label><input v-model="toolForm.name" class="txt" /></div>
        <div class="field">
          <label>工具类型</label>
          <select v-model="toolForm.toolType">
            <option value="BUILTIN">内置登记（仅元数据）</option>
            <option value="HTTP">HTTP 接口（可被工作流/对话真实调用）</option>
          </select>
        </div>
        <div class="field">
          <label>分类</label>
          <select v-model="toolForm.cat"><option>数据库</option><option>Ontology</option><option>业务系统</option><option>分析</option><option>消息</option></select>
        </div>
        <div class="field"><label>说明</label><input v-model="toolForm.desc" class="txt" /></div>
        <!-- HTTP 工具配置区：地址、方法、鉴权、模板与超时 -->
        <template v-if="toolForm.toolType === 'HTTP'">
          <div class="field full">
            <label>请求地址 *（支持 <span v-pre>{{变量}}</span> 模板，如 <span v-pre>{{question}}</span>）</label>
            <input v-model="toolForm.endpoint" class="txt mono" placeholder="https://api.example.com/tickets/deviceId" />
          </div>
          <div class="field">
            <label>请求方法</label>
            <select v-model="toolForm.method"><option>GET</option><option>POST</option><option>PUT</option><option>PATCH</option><option>DELETE</option></select>
          </div>
          <div class="field">
            <label>鉴权方式</label>
            <select v-model="toolForm.authType">
              <option value="none">无需鉴权</option>
              <option value="bearer">Bearer Token（Authorization 头）</option>
              <option value="api_key">API Key（X-API-Key 头）</option>
            </select>
          </div>
          <div class="field">
            <label>鉴权值{{ toolForm.id ? '（留空保留原值）' : '' }}</label>
            <input v-model="toolForm.authValue" class="txt mono" type="password" autocomplete="new-password" placeholder="Token / API Key" />
          </div>
          <div class="field">
            <label>超时（毫秒，1000~60000）</label>
            <input v-model.number="toolForm.timeoutMs" type="number" min="1000" max="60000" class="txt" />
          </div>
          <div class="field full">
            <label>请求头（JSON 对象，可选，值支持 <span v-pre>{{变量}}</span>）</label>
            <textarea v-model="toolForm.headers" class="txt mono" rows="2" placeholder='{"X-Trace": "traceId"}'></textarea>
          </div>
          <div class="field full">
            <label>请求体模板（POST/PUT/PATCH 生效，支持 <span v-pre>{{变量}}</span>）</label>
            <textarea v-model="toolForm.bodyTemplate" class="txt mono" rows="2" placeholder='{"title": "问题"}'></textarea>
          </div>
          <div class="field full">
            <label>参数 Schema（Function Calling 用 JSON Schema，可选）</label>
            <textarea v-model="toolForm.paramsSchema" class="txt mono" rows="2" placeholder='{"type":"object","properties":{"deviceId":{"type":"string","description":"设备编号"}}}'></textarea>
          </div>
        </template>
        <!-- 内置登记类型沿用原字段 -->
        <template v-else>
          <div class="field"><label>连接</label><input v-model="toolForm.conn" class="txt" /></div>
          <div class="field">
            <label>权限</label>
            <select v-model="toolForm.perms"><option>只读</option><option>读写</option><option>执行</option><option>发送</option></select>
          </div>
          <div class="field"><label>配额</label><input v-model="toolForm.limit" class="txt" placeholder="如 1000 行" /></div>
        </template>
        <div class="field"><label>启用</label><label class="row" style="height: 32px"><input v-model="toolForm.on" type="checkbox" class="checkbox" /> 启用该工具</label></div>
      </div>
      <template #footer>
        <button class="btn" @click="toolModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitTool">保存</button>
      </template>
    </Modal>

    <!-- MCP 弹窗：新增/编辑 MCP 服务（名称、传输方式、Endpoint、鉴权、暴露工具） -->
    <Modal v-model="mcpModal" :title="mcpForm.id ? '编辑 MCP 服务' : '新增 MCP 服务'" width="wide">
      <div class="form-grid">
        <div class="field"><label>名称 *</label><input v-model="mcpForm.name" class="txt" /></div>
        <div class="field">
          <label>传输方式</label>
          <select v-model="mcpForm.trans"><option value="stdio">stdio</option><option value="SSE">SSE</option><option value="Streamable HTTP">Streamable HTTP</option></select>
        </div>
        <div class="field full"><label>说明</label><input v-model="mcpForm.desc" class="txt" /></div>
        <div class="field"><label>Endpoint</label><input v-model="mcpForm.endpoint" class="txt mono" /></div>
        <div class="field">
          <label>鉴权方式</label>
          <select v-model="mcpForm.auth"><option>无需鉴权</option><option>API Key</option><option>Bearer Token</option></select>
        </div>
        <div class="field"><label>密钥（可选）</label><input v-model="mcpForm.secret" class="txt" type="password" placeholder="连接地址不变时，留空保留原密钥" /></div>
        <div class="field full"><label>暴露工具</label><input v-model="mcpForm.tools" class="txt" placeholder="如 query / describe / schema" /></div>
      </div>
      <template #footer>
        <button class="btn" @click="mcpModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitMcp">保存</button>
      </template>
    </Modal>

    <!-- Skill 弹窗：新增/编辑 Skill（名称、触发条件、Prompt、关联工具、优先级/阈值、启用状态） -->
    <Modal v-model="skillModal" :title="skillForm.id ? '编辑 Skill' : '新增 Skill'" width="wide">
      <div class="form-grid">
        <div class="field"><label>名称 *</label><input v-model="skillForm.name" class="txt" /></div>
        <div class="field">
          <label>触发条件</label>
          <input
            v-model="skillForm.trigger"
            class="txt"
            placeholder='如 当用户询问设备告警时 或 {"any":["诊断"],"all":["储能"],"none":["预测"],"regex":["告警编号\\d+"]}'
          />
        </div>
        <div class="field full"><label>说明</label><input v-model="skillForm.desc" class="txt" /></div>
        <div class="field full"><label>Prompt</label><textarea v-model="skillForm.prompt" class="txt" rows="3"></textarea></div>
        <div class="field"><label>关联工具</label><input v-model="skillForm.tools" class="txt" placeholder="逗号分隔" /></div>
        <div class="field"><label>优先级（同分时高优先级优先）</label><input v-model="skillForm.priority" class="txt" type="number" min="0" /></div>
        <div class="field"><label>最低命中分（留空使用默认 1.2）</label><input v-model="skillForm.minScore" class="txt" type="number" step="0.1" placeholder="如 1.2" /></div>
        <div class="field"><label>启用</label><label class="row" style="height: 32px"><input v-model="skillForm.on" type="checkbox" class="checkbox" /> 启用该 Skill</label></div>
      </div>
      <template #footer>
        <button class="btn" @click="skillModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitSkill">保存</button>
      </template>
    </Modal>

    <!-- Skill 匹配测试弹窗：输入问题并选择候选 Skill，查看命中分数/证据与逐 Skill 诊断明细 -->
    <Modal v-model="skillTestModal" title="Skill 匹配测试" width="wide">
      <div class="form-grid">
        <div class="field full">
          <label>测试问题 *</label>
          <input v-model="skillTestForm.question" class="txt" placeholder="输入用户问题，如：储能柜有哪些告警？" @keyup.enter="runSkillTest" />
        </div>
        <div class="field full">
          <label>候选 Skill（不选默认全部已启用 Skill）</label>
          <div style="display: flex; flex-wrap: wrap; gap: 6px 12px; padding: 4px 0">
            <label
              v-for="s in skills"
              :key="s.id"
              :title="s.trigger"
              style="display: inline-flex; align-items: center; gap: 4px; font-size: 12px; cursor: pointer"
            >
              <input type="checkbox" :value="s.id" v-model="skillTestForm.skillIds" />
              {{ s.name }}{{ s.on ? '' : '（已停用）' }}
            </label>
          </div>
        </div>
        <div class="field"><label>TopK（留空使用默认 2）</label><input v-model="skillTestForm.maxHits" class="txt" type="number" min="0" /></div>
        <div class="field"><label>最低分覆盖（留空使用默认/技能配置）</label><input v-model="skillTestForm.minScore" class="txt" type="number" step="0.1" /></div>
      </div>
      <div v-if="skillTestResult" style="margin-top: 12px">
        <div class="card-title"><span>命中结果（{{ skillTestResult.matched?.length || 0 }}）</span></div>
        <div v-if="skillTestResult.matched?.length" class="table-wrap">
          <table>
            <thead>
              <tr><th>排名</th><th>Skill</th><th>分数</th><th>命中证据</th></tr>
            </thead>
            <tbody>
              <tr v-for="m in skillTestResult.matched" :key="m.id">
                <td>#{{ m.rank }}</td>
                <td class="bold" style="color: var(--text)">{{ m.name }}<div class="fs12 muted">{{ m.trigger }}</div></td>
                <td>{{ m.score }}</td>
                <td class="fs12">
                  <span v-for="(e, i) in (m.matchedBy || [])" :key="i" class="tag" style="margin-right: 4px">
                    {{ e.type }}: {{ e.term }}<template v-if="e.via"> → {{ e.via }}</template>（{{ e.weight }}）
                  </span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="empty" style="padding: 12px">没有 Skill 命中当前问题</div>
        <div class="card-title" style="margin-top: 12px"><span>全部候选诊断（{{ skillTestResult.details?.length || 0 }}）</span></div>
        <div class="table-wrap">
          <table>
            <thead>
              <tr><th>Skill</th><th>分数</th><th>阈值</th><th>结果</th><th>原因 / 证据</th></tr>
            </thead>
            <tbody>
              <tr v-for="d in skillTestResult.details" :key="d.id">
                <td class="bold" style="color: var(--text)">{{ d.name }}</td>
                <td>{{ d.score }}</td>
                <td>{{ d.threshold }}</td>
                <td><span class="tag" :class="d.matched ? 'green' : 'gray'">{{ d.matched ? '命中' : '未命中' }}</span></td>
                <td class="fs12">
                  {{ skillTestReason(d.reason) }}
                  <template v-if="d.matchedBy?.length"> · {{ d.matchedBy.map((e) => e.type + ':' + e.term).join('，') }}</template>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="skillTestModal = false">关闭</button>
        <button class="btn btn-primary" :disabled="skillTestBusy" @click="runSkillTest">{{ skillTestBusy ? '测试中…' : '开始测试' }}</button>
      </template>
    </Modal>

    <!-- Prompt 预览弹窗：展示 LLM 节点最终发给模型的 System / User 消息与模型解析信息 -->
    <Modal v-model="promptPreviewModal" title="模型最终收到（Prompt 预览）" width="wide">
      <div v-if="managedModel" class="note">预览不生成回答。检索知识片段时，硅基流动将处理检索问题，请仅输入公开示例。</div>
      <div class="row mb12" style="gap: 8px; align-items: flex-end">
        <div class="field grow">
          <label>预览问题</label>
          <input v-model="promptPreviewQuestion" class="txt" placeholder="输入用于预览的问题" @keyup.enter="runPromptPreview" />
        </div>
        <button class="btn btn-primary" :disabled="promptPreviewLoading" @click="runPromptPreview">
          {{ promptPreviewLoading ? '生成中…' : '重新生成预览' }}
        </button>
      </div>
      <div v-if="promptPreviewResult">
        <div class="row mb12" style="gap: 8px; flex-wrap: wrap">
          <button class="btn btn-sm" :class="promptPreviewTab === 'user' ? 'btn-primary' : ''" @click="promptPreviewTab = 'user'">User 消息</button>
          <button class="btn btn-sm" :class="promptPreviewTab === 'system' ? 'btn-primary' : ''" @click="promptPreviewTab = 'system'">System 消息</button>
          <button class="btn btn-sm" :class="promptPreviewTab === 'model' ? 'btn-primary' : ''" @click="promptPreviewTab = 'model'">模型信息</button>
        </div>
        <div v-if="promptPreviewTab === 'user'" class="prompt-preview-box">{{ promptPreviewResult.user }}</div>
        <div v-else-if="promptPreviewTab === 'system'" class="prompt-preview-box">{{ promptPreviewResult.system }}</div>
        <div v-else class="table-wrap">
          <table>
            <tbody>
              <tr><th style="width: 140px">实际模型</th><td class="mono">{{ promptPreviewResult.model }}</td></tr>
              <tr>
                <th>模型来源</th>
                <td>{{ promptPreviewModelSource(promptPreviewResult.modelSource) }}</td>
              </tr>
              <tr><th>模型配置</th><td>{{ promptPreviewResult.modelSource === 'managed' ? '服务端统一管理' : promptPreviewResult.modelConfigResolved ? '已解析并透传' : '未解析到对应模型配置（将回退环境变量/默认）' }}</td></tr>
              <tr v-if="!managedModel"><th>Temperature / Max Tokens</th><td class="mono">{{ promptPreviewResult.temperature ?? '默认' }} / {{ promptPreviewResult.maxTokens ?? '默认' }}</td></tr>
              <tr>
                <th>上下文来源</th>
                <td class="fs12">
                  <template v-if="promptPreviewResult.contextSources?.length">
                    <span v-for="s in promptPreviewResult.contextSources" :key="s.nodeId + s.nodeType" class="tag" style="margin-right: 4px">
                      {{ s.label }}（{{ s.nodeType }} · {{ s.enabled ? '注入 ' + s.count : '未启用' }}）
                    </span>
                  </template>
                  <span v-else>无</span>
                </td>
              </tr>
              <tr>
                <th>注入规模</th>
                <td>本体 {{ promptPreviewResult.contextCounts?.ontology ?? 0 }} 条 · 知识片段 {{ promptPreviewResult.contextCounts?.kb ?? 0 }} 条 · Skill {{ promptPreviewResult.contextCounts?.skill ?? 0 }} 个</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="promptPreviewResult.warnings?.length" class="fs12" style="color: var(--warning, #d48806); margin-top: 8px">
          提示：{{ promptPreviewResult.warnings.join('；') }}
        </div>
      </div>
      <div v-else-if="!promptPreviewLoading" class="empty" style="padding: 16px">点击「重新生成预览」查看模型最终输入</div>
      <template #footer>
        <button class="btn" @click="promptPreviewModal = false">关闭</button>
      </template>
    </Modal>

    <!-- 模型弹窗：接入/编辑模型配置（名称、角色、提供方、Endpoint、API Key、参数） -->
    <Modal v-model="modelModal" :title="modelForm.id ? '编辑模型配置' : '接入模型'" width="wide">
      <div class="form-grid">
        <div class="field"><label>模型名称 *</label><input v-model="modelForm.name" class="txt" /></div>
        <div class="field">
          <label>角色</label>
          <select v-model="modelForm.role"><option>默认</option><option>备用</option><option>检索</option><option>已接入</option></select>
        </div>
        <div class="field full"><label>说明</label><input v-model="modelForm.desc" class="txt" /></div>
        <div class="field"><label>提供方</label><input v-model="modelForm.provider" class="txt" /></div>
        <div class="field"><label>Endpoint</label><input v-model="modelForm.endpoint" class="txt mono" /></div>
        <div class="field"><label>API Key</label><input v-model="modelForm.key" class="txt" type="password" placeholder="连接地址不变时，留空保留原密钥" /></div>
        <div class="field"><label>Temperature</label><input v-model="modelForm.temp" class="txt" /></div>
        <div class="field"><label>上下文长度</label><input v-model="modelForm.ctx" class="txt" placeholder="如 64K" /></div>
      </div>
      <template #footer>
        <button class="btn" @click="modelModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitModel">保存</button>
      </template>
    </Modal>

    <!-- 调度与容错配置弹窗：定时 Cron 调度、事件触发标识、失败重试/间隔、执行超时 -->
    <Modal v-model="opsModal" title="调度、事件触发与容错" width="wide">
      <div class="form-grid">
        <div class="field full">
          <label>定时调度（Spring Cron 6 段表达式，如 0 0 8 * * * 表示每天 8 点）</label>
          <div class="row">
            <input v-model="opsForm.scheduleCron" class="txt grow mono" placeholder="0 0 8 * * *" />
            <label class="row" style="gap: 6px; white-space: nowrap"><input v-model="opsForm.scheduleEnabled" type="checkbox" class="checkbox" /> 启用定时调度</label>
          </div>
          <div v-if="opsForm.nextRunAt" class="fs12 muted" style="margin-top: 4px">下次调度：{{ opsForm.nextRunAt }}</div>
        </div>
        <div class="field full">
          <label>定时调度默认输入（JSON）</label>
          <textarea v-model="opsForm.scheduleInputsText" class="txt mono" rows="4" placeholder='{"question":"定时任务示例"}'></textarea>
        </div>
        <div class="field">
          <label>事件触发标识（如 alarm.created / device.offline）</label>
          <input v-model="opsForm.eventKey" class="txt mono" placeholder="alarm.created" />
        </div>
        <div class="field">
          <label>事件触发</label>
          <label class="row" style="height: 32px"><input v-model="opsForm.eventEnabled" type="checkbox" class="checkbox" /> 启用事件触发</label>
        </div>
        <div class="field">
          <label>失败最大重试次数</label>
          <input v-model.number="opsForm.maxRetries" type="number" min="0" max="10" class="txt" />
        </div>
        <div class="field">
          <label>重试间隔（秒）</label>
          <input v-model.number="opsForm.retryIntervalSec" type="number" min="1" max="3600" class="txt" />
        </div>
        <div class="field">
          <label>执行超时（秒，0 表示不限制）</label>
          <input v-model.number="opsForm.timeoutSec" type="number" min="0" max="3600" class="txt" />
        </div>
      </div>
      <div class="note" style="margin-top: 0">
        外部系统可携带 API Key 调用 <span class="mono">POST /open/v1/workflows/事件标识/trigger</span>（请求头 <span class="mono">Authorization: Bearer &lt;API Key&gt;</span>）触发已启用事件的工作流；
        定时与事件触发均按最新发布版本执行，失败后按重试配置自动重试。API Key 需在保存并启用本事件后签发。
      </div>
      <div class="row" style="margin-top: 8px">
        <button class="btn btn-sm" :disabled="!opsForm.eventKey" @click="openEventKeyModal">签发 / 查看事件触发 API Key</button>
        <span v-if="!opsForm.eventKey" class="fs12 muted">请先填写事件触发标识</span>
      </div>
      <template #footer>
        <button class="btn" @click="opsModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="saveOps">保存配置</button>
      </template>
    </Modal>
    <!-- 事件触发 API Key 弹窗：绑定当前工作流事件标识 -->
    <OpenAccessModal v-model="eventKeyModal" target-type="workflow" :target-key="opsForm.eventKey" :target-name="currentDefName || '工作流事件'" />
    <Modal :model-value="leaveOpen" title="有未保存的更改" @update:model-value="resolveLeave('cancel')">
      离开前是否保存「{{ currentDefName }}」的草稿？
      <template #footer>
        <button class="btn" @click="resolveLeave('cancel')">取消</button>
        <button class="btn btn-danger" @click="resolveLeave('discard')">放弃修改</button>
        <button class="btn btn-primary" @click="resolveLeave('save')">保存并继续</button>
      </template>
    </Modal>

  </div>
</template>

<script setup lang="ts">
import { computed, markRaw, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import {
  Aim, ArrowDown, ArrowRight, ArrowUp, Back, Brush, ChatDotRound, Close, EditPen, Expand, Fold,
  FullScreen, Link, Minus, MoreFilled, Plus, Promotion, Refresh, Share, Tickets, VideoPlay,
} from '@element-plus/icons-vue'
import NodeIcon, { nodeInfo } from '../components/workbench/NodeIcon.vue'
import TrialDrawer from '../components/workbench/TrialDrawer.vue'
import { relatedTypes, scopeWarning } from '../components/workbench/ontologyScope'
import { ElMessage, ElMessageBox } from 'element-plus'
import { EdgeLabelRenderer, VueFlow } from '@vue-flow/core'
import FlowNode, { nodeSize } from '../components/FlowNode.vue'
import ChartBox from '../components/ChartBox.vue'
import Modal from '../components/Modal.vue'
import OpenAccessModal from '../components/OpenAccessModal.vue'
import { http } from '../utils/http'
import { sseRequest } from '../utils/sse'
import ManagedNotice from '../components/ManagedNotice.vue'
import { useManagedModel } from '../utils/managedModel'

const canvas = ref<InstanceType<typeof VueFlow> | null>(null)
const router = useRouter()
const route = useRoute()
const nodeTypes = { wf: markRaw(FlowNode) }
const inputVarLabel = '{' + '{input}}'
const defaultEdgeOptions = {
  animated: false,
  style: { stroke: '#9d92c6', strokeWidth: 1.8 },
  markerEnd: 'arrowclosed',
}

// ==================== 基础状态 ====================
const { managedModel, loadModel } = useManagedModel()

// 当前激活的页签：canvas 编排画布 / runs 运行记录 / approvals 人工审核 / meta 工具与模型
const openApprovals = computed(() => route.query.tab === 'approvals' && !route.query.defId)
const activeTab = ref('canvas')
const visibleTab = computed(() => openApprovals.value ? 'approvals' : activeTab.value)
// 全局提交中标记，用于禁用保存/校验/发布等按钮，避免重复请求
const busy = ref(false)
// 工作流定义列表
const defs = ref<any[]>([])
// 当前编辑的工作流定义 ID 及基础信息
const currentDefId = ref<number | null>(null)
const currentDefName = ref('')
const currentDefCode = ref('')
const currentDefType = ref('工作流')
const currentDefDesc = ref('')
// 当前工作流状态（草稿 / 已发布等）
const currentStatus = ref('草稿')
const references = ref<any[]>([])
// 调度与容错配置（定时 Cron、默认输入 JSON 文本、事件触发、重试与超时）
const currentScheduleCron = ref('')
const currentScheduleEnabled = ref(false)
const currentScheduleInputsText = ref('{}')
const currentNextRunAt = ref('')
const currentEventKey = ref('')
const currentEventEnabled = ref(false)
const currentMaxRetries = ref(0)
const currentRetryIntervalSec = ref(5)
const currentTimeoutSec = ref(0)
// 当前工作流的历史发布版本列表
const versions = ref<any[]>([])
// 顶部 KPI 统计数据（工作流数、运行数、成功数、待审核数）
const stats = ref<any>({})

// 画布中的节点与连线（VueFlow 双向绑定数据）
const nodes = ref<any[]>([])
const edges = ref<any[]>([])
// 当前选中的对象类型（node / edge / 空）与对象 ID，用于右侧配置面板联动
const selectedType = ref<'node' | 'edge' | ''>('')
const selectedId = ref('')

// ==================== 节点元信息 ====================
// 节点库按用途分组，节点类型与白板共用图标和名称
const paletteGroups = [
  {
    title: '基础节点',
    items: [
      { kind: 'start', label: '开始', desc: '工作流入口' },
      { kind: 'end', label: '结束', desc: '工作流出口' },
    ],
  },
  {
    title: 'AI 能力',
    items: [
      { kind: 'llm', label: '大模型', desc: '调用 LLM 生成内容' },
      { kind: 'kb', label: '知识检索', desc: 'pgvector 向量召回' },
      { kind: 'ontology', label: '本体查询', desc: '动态本体检索 / 内置关联查询 / SPARQL' },
      { kind: 'skill', label: 'Skill 注入', desc: '命中 Skills 并注入提示词' },
      { kind: 'agent_auto', label: '自主工具智能体', desc: '自主调用内置工具 / MCP / Skills' },
    ],
  },
  {
    title: '逻辑与工具',
    items: [
      { kind: 'condition', label: '条件分支', desc: '按表达式路由分支' },
      { kind: 'tool', label: '工具调用', desc: '工单 / 自定义工具' },
      { kind: 'human', label: '人工审核', desc: '挂起等待人工审批' },
      { kind: 'http', label: 'HTTP 请求', desc: '调用外部接口' },
      { kind: 'code', label: '代码节点', desc: '自定义处理' },
    ],
  },
]

// 全部节点类型下拉选项（用于右侧节点配置面板切换节点类型）
const allKinds = Object.entries(nodeInfo).map(([kind, { label }]) => ({ kind, label }))

const middleKinds = paletteGroups.flatMap(g => g.items).filter(item => !['start', 'end'].includes(item.kind))
const paletteOpen = ref(true)
const nodeSearch = ref('')
const filteredGroups = computed(() => {
  const term = nodeSearch.value.trim().toLowerCase()
  if (!term) return paletteGroups
  return paletteGroups.map(group => ({
    ...group, items: group.items.filter(item => [item.kind, item.label, item.desc].some(v => v.toLowerCase().includes(term))),
  })).filter(group => group.items.length)
})

// 根据节点类型标识获取中文名称，未匹配时回退为原始 kind
function kindLabel(kind: string) {
  return nodeInfo[kind]?.label || kind
}

// 返回指定节点类型的默认配置结构，用于新增节点、切换节点类型时初始化 config
function defaultNodeConfig(kind: string): any {
  switch (kind) {
    case 'start':
      return { description: '接收工作流输入' }
    case 'end':
      return { description: '输出处理结果' }
    case 'llm':
      return { systemPrompt: '你是能源运营领域的智能助手。', userPrompt: '请处理以下输入：{{input}}', model: '', temperature: '', maxTokens: '', description: '调用大模型生成内容' }
    case 'kb':
      // 指定知识库：spaceIds 存储选中的知识空间 ID 数组，空数组表示使用智能体绑定/全部知识库
      return { query: '{{question}}', topK: 5, threshold: 0, spaceIds: [], description: '召回知识库片段' }
    case 'ontology':
      // 默认使用「按本体匹配」模式：选择本体对象类型 + 关键词模板；sparql 字段保留用于自定义 SPARQL 模式
      return {
        mode: 'match',
        objectTypes: [],
        keyword: '{{question}}',
        limit: 20,
        sparql: 'SELECT ?s ?p ?o WHERE { GRAPH <urn:ontology:schema> { ?s ?p ?o } } LIMIT 20',
        description: '按问题动态检索本体对象、实例属性与关联关系',
      }
    case 'skill':
      return { skillIds: [], prompt: '', description: '仅匹配并注入勾选的 Skills 提示词' }
    case 'agent_auto':
      return { systemPrompt: '你是能源运营业务智能体，请根据用户问题自主调用工具获取真实数据并给出可执行建议。', userPrompt: '{{question}}', skillIds: [], tools: '', model: '', description: '自主 Function Calling / MCP 工具调用' }
    case 'tool':
      return { tool: 'create_workorder', priority: '高', assignee: '工程师甲', description: '调用工具并回写结果' }
    case 'condition':
      return { branches: [{ condition: 'severity in [严重, 重要]', target: '' }], defaultTarget: '', description: '按条件路由' }
    case 'human':
      return { message: '请审核工作流执行结果，通过后继续执行' }
    case 'http':
      return { method: 'GET', url: '', headersText: '', description: '调用外部 HTTP 接口' }
    case 'code':
      return { params: '', description: '代码处理节点' }
    case 'db':
      return { params: '', description: '数据库节点' }
    default:
      return {}
  }
}

// 将后端返回的图节点规范化为 VueFlow 节点结构：补齐默认配置、位置、标签与状态字段
function normalizeNode(raw: any, idx: number) {
  const kind = String(raw?.type || raw?.kind || 'llm').toLowerCase()
  const config = { ...defaultNodeConfig(kind), ...(raw?.config || {}) }
  if (kind === 'condition' && !Array.isArray(config.branches)) {
    config.branches = [{ condition: '', target: '' }]
  }
  // 知识检索节点兼容旧工作流：旧配置用 spaceIdsText 存逗号分隔 ID，这里统一转换为 spaceIds 数字数组
  if (kind === 'kb') {
    if ((!Array.isArray(config.spaceIds) || !config.spaceIds.length) && typeof raw?.config?.spaceIdsText === 'string' && raw.config.spaceIdsText.trim()) {
      config.spaceIds = raw.config.spaceIdsText
        .split(/[,，]/)
        .map((s: string) => Number(s.trim()))
        .filter((n: number) => !Number.isNaN(n) && n > 0)
    }
    if (typeof config.spaceIds === 'string') {
      config.spaceIds = config.spaceIds
        .split(/[,，]/)
        .map((s: string) => Number(s.trim()))
        .filter((n: number) => !Number.isNaN(n) && n > 0)
    }
    if (!Array.isArray(config.spaceIds)) config.spaceIds = []
  }
  if (kind === 'http' && config.headers && typeof config.headers !== 'string' && !config.headersText) {
    config.headersText = JSON.stringify(config.headers, null, 2)
  }
  // 本体节点兼容旧工作流：旧配置只有 sparql、没有 mode/objectTypes/keyword，推断为 sparql 模式避免行为变化；
  // 配置了 objectTypes 或 keyword 的按本体匹配模式处理
  if (kind === 'ontology' && typeof config.objectTypes === 'string') {
    config.objectTypes = config.objectTypes.split(/[,，\s]+/).filter(Boolean)
  }
  if (kind === 'ontology' && raw?.config && raw.config.mode === undefined) {
    const hasMatchConfig = (Array.isArray(raw.config.objectTypes) && raw.config.objectTypes.length > 0) || !!raw.config.keyword
    config.mode = hasMatchConfig ? 'match' : 'sparql'
  }
  // Skill 注入 / 自主智能体节点：统一 skillIds 数组，兼容旧配置 config.skills（对象数组或 ID 数组）
  if (kind === 'skill' || kind === 'agent_auto') {
    let ids: any[] = Array.isArray(config.skillIds) ? config.skillIds : []
    if (!ids.length && Array.isArray(raw?.config?.skills)) {
      ids = raw.config.skills.map((x: any) => (x && typeof x === 'object' ? x.id : x))
    }
    config.skillIds = Array.from(new Set(ids.map((n: any) => Number(n)).filter((n: number) => !Number.isNaN(n) && n > 0)))
  }
  return {
    id: String(raw?.id || `n_${idx}_${Date.now()}`),
    type: 'wf',
    position: raw?.position || { x: 80 + idx * 220, y: 160 },
    data: {
      label: raw?.label || raw?.id || kindLabel(kind),
      kind,
      config,
      status: '',
    },
  }
}

// 将画布上的 VueFlow 节点/连线序列化为后端图定义结构（保存草稿、校验、试运行、发布均使用）
function buildGraph() {
  return {
    nodes: nodes.value.map((n) => ({
      id: n.id,
      type: n.data.kind,
      label: n.data.label,
      position: { x: Math.round(n.position?.x || 0), y: Math.round(n.position?.y || 0) },
      config: cleanConfig(n.data.kind, n.data.config || {}),
    })),
    edges: edges.value.map((e) => ({ id: e.id, source: e.source, target: e.target })),
  }
}

// 清理节点配置中的前端辅助字段（如 headersText、spaceIdsText），并按节点类型转换数值/拆分参数
function cleanConfig(kind: string, cfg: any) {
  const copy: any = { ...cfg }
  if (kind === 'http' && copy.headersText) {
    try {
      copy.headers = JSON.parse(copy.headersText)
    } catch {
      // 保留原文本，忽略非法 JSON
    }
  }
  delete copy.spaceIdsText
  delete copy.headersText
  if (kind === 'kb') {
    copy.topK = Number(copy.topK) || 5
    copy.threshold = Number(copy.threshold) || 0
    // 兼容旧字段 spaceIdsText；最终统一保存为数字数组 spaceIds
    if ((!Array.isArray(cfg.spaceIds) || !cfg.spaceIds.length) && typeof cfg.spaceIdsText === 'string' && cfg.spaceIdsText.trim()) {
      copy.spaceIds = cfg.spaceIdsText.split(/[,，]/).map((s: string) => Number(s.trim())).filter((n: number) => !Number.isNaN(n) && n > 0)
    }
    if (!Array.isArray(copy.spaceIds)) copy.spaceIds = []
    copy.spaceIds = copy.spaceIds
      .map((n: any) => Number(n))
      .filter((n: number) => !Number.isNaN(n) && n > 0)
  }
  if (kind === 'llm') {
    // 模型名去除首尾空白；空字符串表示使用智能体绑定 / 全局默认模型
    if (copy.model !== undefined && copy.model !== null) copy.model = String(copy.model).trim()
    if (copy.temperature !== '' && copy.temperature !== undefined) copy.temperature = Number(copy.temperature)
    if (copy.maxTokens !== '' && copy.maxTokens !== undefined) copy.maxTokens = Number(copy.maxTokens)
    // 上下文来源：仅保存显式数组（空数组表示全部关闭）；未配置时删除字段以走默认“自动注入全部上游”
    if (Array.isArray(copy.contextSources)) copy.contextSources = copy.contextSources.map((s: any) => String(s))
    else delete copy.contextSources
  }
  // 本体节点：规范化匹配模式、对象类型列表与返回条数（1~50）
  if (kind === 'ontology') {
    copy.mode = ['sparql', 'related'].includes(copy.mode) ? copy.mode : 'match'
    if (typeof copy.objectTypes === 'string') {
      copy.objectTypes = copy.objectTypes.split(/[,，\s]+/).map((s: string) => s.trim()).filter(Boolean)
    }
    if (!Array.isArray(copy.objectTypes)) copy.objectTypes = []
    copy.limit = Math.min(Math.max(Number(copy.limit) || 20, 1), 50)
    if (copy.keyword === undefined || copy.keyword === null) copy.keyword = '{{question}}'
  }
  // Skill 注入 / 自主智能体节点：规范化 skillIds；已绑定 ID 时移除旧 skills 快照，由后端按最新 Skill 定义解析
  if (kind === 'skill' || kind === 'agent_auto') {
    let ids: any[] = Array.isArray(copy.skillIds) ? copy.skillIds : []
    if (!ids.length && Array.isArray(copy.skills)) {
      ids = copy.skills.map((x: any) => (x && typeof x === 'object' ? x.id : x))
    }
    copy.skillIds = Array.from(new Set(ids.map((n: any) => Number(n)).filter((n: number) => !Number.isNaN(n) && n > 0)))
    if (copy.skillIds.length) {
      delete copy.skills
    } else if (!(Array.isArray(copy.skills) && copy.skills.every((x: any) => x && typeof x === 'object' && x.id))) {
      delete copy.skills
    }
  }
  return copy
}

// 当前选中的节点对象（选中类型为 node 时按 selectedId 查找）
const selectedNode = computed(() => {
  if (selectedType.value !== 'node') return null
  return nodes.value.find((n) => n.id === selectedId.value) || null
})
// 当前选中的连线对象（选中类型为 edge 时按 selectedId 查找）
const selectedEdge = computed(() => {
  if (selectedType.value !== 'edge') return null
  return edges.value.find((e) => e.id === selectedId.value) || null
})

// 根据节点 ID 返回「标签（ID）」格式文本，用于连线配置面板展示起止节点
function nodeLabelById(id: string) {
  const n = nodes.value.find((x) => x.id === id)
  return n ? `${n.data.label}（${id}）` : id
}

// ==================== 画布交互 ====================
const board = ref<HTMLElement | null>(null)
const focused = ref(false)
const zoom = ref(1)
const logsOpen = ref(false)
function toggleLogs() {
  logsOpen.value = !logsOpen.value
  if (logsOpen.value) scrollRunLog()
}

function overlayOpen() {
  return trialOpen.value || !!document.querySelector('.modal-mask, .el-tooltip__trigger[aria-expanded="true"]')
    || !!document.querySelector('.el-message-box')?.getClientRects().length
}

function exitFocus(event: KeyboardEvent) {
  if (event.key === 'Escape' && focused.value && !event.defaultPrevented && !overlayOpen()) focused.value = false
}

// Vue Flow 按真实选区删除，支持拖动选中和多选，删除节点时自动移除相连的边。
function canvasDeleteKey(event: KeyboardEvent) {
  if (event.key !== 'Delete' && event.key !== 'Backspace') return false
  if (event.type === 'keyup') return true
  if (event.defaultPrevented || event.isComposing || event.repeat || locked.value || overlayOpen()) return false
  if (event.altKey || event.metaKey || event.ctrlKey || event.shiftKey) return false
  const target = event.target
  if (!(target instanceof Element) || target.closest('input, textarea, select, [contenteditable], [role="textbox"]')) return false
  return target === document.body || !!board.value?.contains(target) || !!target.closest('.wb-palette, .wb-warning')
}

// 布局变更后等 Vue Flow 测量完新尺寸，只改变视口，不写回节点坐标。
let fitFrame = 0
function scheduleFit() {
  cancelAnimationFrame(fitFrame)
  fitFrame = requestAnimationFrame(fitCanvas)
}
function fitCanvas() {
  canvas.value?.fitView({ padding: { x: '38px', y: '68px' }, maxZoom: 1.1 })
}
watch(board, (el, _, onCleanup) => {
  if (!el) return
  const observer = new ResizeObserver(scheduleFit)
  observer.observe(el)
  onCleanup(() => {
    observer.disconnect()
    cancelAnimationFrame(fitFrame)
  })
}, { flush: 'post' })

// 以节点中心对准鼠标落点，平移与缩放后也使用当前视口换算。
function nodePosition(x: number, y: number) {
  const pos = canvas.value!.screenToFlowCoordinate({ x, y })
  return { x: Math.round(pos.x - nodeSize.width / 2), y: Math.round(pos.y - nodeSize.height / 2) }
}

// 节点面板开始拖拽：把节点类型写入 dataTransfer，供画布 drop 时读取
function onPaletteDragStart(e: DragEvent, kind: string) {
  e.dataTransfer?.setData('application/wf-node', kind)
  if (e.dataTransfer) e.dataTransfer.effectAllowed = 'move'
}

// 画布放置：从 dataTransfer 读取节点类型，按落点坐标新增节点
function onDrop(e: DragEvent) {
  const kind = e.dataTransfer?.getData('application/wf-node')
  if (!canvas.value || !allKinds.some(item => item.kind === kind)) return
  addNode(kind, nodePosition(e.clientX, e.clientY))
}

// 从可见区域中心开始寻找空位，避免多个节点叠在一起或挡住默认连线。
function addNodeAtCenter(kind: string) {
  if (!canvas.value || !board.value) return
  const rect = board.value.getBoundingClientRect()
  const pos = nodePosition(rect.x + rect.width / 2, rect.y + rect.height / 2)
  const occupied = (y: number) => nodes.value.some(n =>
    Math.abs(n.position.x - pos.x) < nodeSize.width + 20 && Math.abs(n.position.y - y) < nodeSize.height + 20)
  let offset = edges.value.length ? 1 : 0
  while (occupied(pos.y + offset * 106)) offset = offset > 0 ? -offset : 1 - offset
  addNode(kind, { x: pos.x, y: pos.y + offset * 106 })
}

// 创建新节点并自动选中，节点 ID 为「类型_随机串」
function addNode(kind: string, pos: { x: number; y: number }) {
  const id = `${kind}_${Math.random().toString(36).slice(2, 7)}`
  const node = {
    id,
    type: 'wf',
    position: pos,
    data: { label: kindLabel(kind), kind, config: defaultNodeConfig(kind), status: '' },
  }
  nodes.value.push(node)
  focusNode(id)
  return id
}

// 只在起止节点间有足够空间的单条直连上提供插入操作，不自动改写已编排的连线。
const firstStep = computed(() => {
  if (nodes.value.length !== 2 || edges.value.length !== 1) return null
  const { source, target } = edges.value[0]
  const start = nodes.value.find(n => n.id === source && n.data.kind === 'start')?.position
  const end = nodes.value.find(n => n.id === target && n.data.kind === 'end')?.position
  if (!start || !end || end.x - start.x < 2 * nodeSize.width + 64) return null
  return { source, target, x: (start.x + end.x + nodeSize.width) / 2, y: (start.y + end.y + nodeSize.height) / 2 }
})
function insertFirstStep(kind: string) {
  if (!firstStep.value) return
  const { source, target, x, y } = firstStep.value
  const id = addNode(kind, { x: Math.round(x - nodeSize.width / 2), y: Math.round(y - nodeSize.height / 2) })
  edges.value = []
  onConnect({ source, target: id })
  onConnect({ source: id, target })
}

// VueFlow 连线事件：校验自连接与重复连线后追加一条边
function onConnect(params: any) {
  if (!params?.source || !params?.target) return
  if (params.source === params.target) {
    ElMessage.warning('暂不支持节点自连接')
    return
  }
  const dup = edges.value.some((e) => e.source === params.source && e.target === params.target)
  if (dup) {
    ElMessage.info('这两个节点之间已存在连线')
    return
  }
  edges.value.push({
    id: `e_${Date.now()}_${Math.random().toString(36).slice(2, 5)}`,
    source: params.source,
    target: params.target,
    ...defaultEdgeOptions,
  })
}

// 点击节点：选中并切换到节点配置面板
function onNodeClick(evt: any) {
  const node = evt?.node
  if (!node) return
  selectedType.value = 'node'
  selectedId.value = node.id
  // 确保配置结构完整
  if (!node.data.config) node.data.config = defaultNodeConfig(node.data.kind)
}

// 点击连线：选中并切换到连线配置面板
function onEdgeClick(evt: any) {
  const edge = evt?.edge
  if (!edge) return
  selectedType.value = 'edge'
  selectedId.value = edge.id
}

// 点击空白处或关闭配置时同步清空选中状态。
function onPaneClick() {
  canvas.value?.removeSelectedElements()
  selectedType.value = ''
  selectedId.value = ''
}

// 切换节点类型：重置该类型默认配置与运行状态，若标签为默认值则同步更新为新类型名称
function onKindChange() {
  const node = selectedNode.value
  if (!node) return
  const kind = node.data.kind
  node.data.config = defaultNodeConfig(kind)
  node.data.status = ''
  if (!node.data.label || allKinds.some((k) => k.label === node.data.label)) {
    node.data.label = kindLabel(kind)
  }
}

// 删除选中节点，并同时移除所有与之相连的连线
function removeSelectedNode() {
  const node = selectedNode.value
  if (!node) return
  nodes.value = nodes.value.filter((n) => n.id !== node.id)
  edges.value = edges.value.filter((e) => e.source !== node.id && e.target !== node.id)
  selectedType.value = ''
  selectedId.value = ''
}

// 删除选中连线并清空选中状态
function removeSelectedEdge() {
  const edge = selectedEdge.value
  if (!edge) return
  edges.value = edges.value.filter((e) => e.id !== edge.id)
  selectedType.value = ''
  selectedId.value = ''
}

// 清除所有节点的运行状态标记（running / completed / failed）
function resetNodeStatus() {
  nodes.value.forEach((n) => (n.data.status = ''))
}

// 设置指定节点的运行状态，供 FlowNode 组件渲染执行中/完成/失败样式
function setNodeStatus(nodeId: string, status: string) {
  const n = nodes.value.find((x) => x.id === nodeId)
  if (n) n.data.status = status
}

// 将后端图定义载入画布：规范化节点、重建连线、清空选中并在渲染后自动适应画布
function loadGraph(graph: any) {
  const g = graph || {}
  nodes.value = (g.nodes || []).map((n: any, idx: number) => normalizeNode(n, idx))
  edges.value = (g.edges || []).map((e: any, idx: number) => ({
    id: e.id || `e_${idx}_${Date.now()}`,
    source: e.source,
    target: e.target,
    ...defaultEdgeOptions,
  }))
  selectedType.value = ''
  selectedId.value = ''
  nextTick(scheduleFit)
}

// ==================== 工作流定义 ====================
// 拉取工作流定义列表，用于顶部工作流下拉框
async function loadDefs() {
  defs.value = (await http.get('/api/workflow/defs')) || []
}

// 加载单个工作流定义详情：回填基础信息、调度/容错配置、版本列表，并把图定义渲染到画布
async function loadDef(id: number) {
  const d = await http.get(`/api/workflow/defs/${id}`)
  if (!Array.isArray(d.graph?.nodes)) throw new Error('工作流节点读取失败，已保留原始数据，请刷新后重试')
  currentDefId.value = d.id
  currentDefName.value = d.name || ''
  currentDefCode.value = d.code || ''
  currentDefType.value = d.type || '工作流'
  currentDefDesc.value = d.desc || ''
  loadBindings(d)
  currentScheduleCron.value = d.scheduleCron || ''
  currentScheduleEnabled.value = !!d.scheduleEnabled
  currentScheduleInputsText.value = JSON.stringify(d.scheduleInputs || {}, null, 2)
  currentNextRunAt.value = d.nextRunAt || ''
  currentEventKey.value = d.eventKey || ''
  currentEventEnabled.value = !!d.eventEnabled
  currentMaxRetries.value = Number(d.maxRetries || 0)
  currentRetryIntervalSec.value = Number(d.retryIntervalSec || 5)
  currentTimeoutSec.value = Number(d.timeoutSec || 0)
  resetTrial()
  nodeSearch.value = ''
  loadGraph(d.graph)
  saved.value = draft.value
}

const locked = computed(() => busy.value || runStreaming.value)
const search = ref('')
// 预览按白板从左到右展示，不改变存储的节点顺序。
function previewNodes(graph: any) {
  if (!Array.isArray(graph?.nodes)) return []
  return [...graph.nodes].sort((a, b) => (a.position?.x ?? 0) - (b.position?.x ?? 0)).slice(0, 4)
}
const visibleDefs = computed(() => {
  const key = search.value.trim().toLowerCase()
  return defs.value.filter(d => [d.name, d.code].some(v => String(v || '').toLowerCase().includes(key)))
})
function changeOntologyMode(config: any) {
  if (config.mode !== 'related') return
  const allowed = relatedTypes.map(t => t.code)
  const selected = Array.isArray(config.objectTypes) ? config.objectTypes.filter((t: string) => allowed.includes(t)) : []
  config.objectTypes = selected.length ? selected : allowed
}
const unreachable = computed(() => {
  const start = nodes.value.find(n => n.data.kind === 'start')
  if (!start) return []
  const seen = new Set<string>([start.id])
  const links = new Map<string, string[]>()
  for (const n of nodes.value) {
    const cfg = n.data.config
    if (['condition', 'branch'].includes(n.data.kind)) {
      links.set(n.id, [...(cfg.branches || []).map((b: any) => b.target), cfg.defaultTarget || cfg.default].filter(Boolean))
    }
  }
  for (const edge of edges.value) {
    if (!links.has(edge.source)) links.set(edge.source, [])
    links.get(edge.source)!.push(edge.target)
  }
  for (const id of seen) for (const next of links.get(id) || []) seen.add(next)
  return nodes.value.filter(n => !seen.has(n.id))
})
function focusNode(id: string) {
  selectedType.value = 'node'
  selectedId.value = id
  nextTick(() => {
    const node = canvas.value?.findNode(id)
    if (node) canvas.value?.addSelectedNodes([node])
    scheduleFit()
  })
}

const detailsOpen = ref(false)
const details = reactive({ name: '', desc: '' })
function editDetails() {
  Object.assign(details, { name: currentDefName.value, desc: currentDefDesc.value })
  detailsOpen.value = true
}
function applyDetails() {
  currentDefName.value = details.name.trim()
  currentDefDesc.value = details.desc
  detailsOpen.value = false
}

const draftChanged = ref(false)
const saved = ref('')
// 不把画布选择、拖拽状态、试问日志等瞬时数据计为草稿修改。
const draft = computed(() => JSON.stringify({
  name: currentDefName.value, desc: currentDefDesc.value,
  nodes: nodes.value.map(n => [n.id, n.data.kind, n.data.label, n.data.config, n.position.x, n.position.y]),
  edges: edges.value.map(e => [e.id, e.source, e.target]),
  settings: [currentScheduleCron.value, currentScheduleEnabled.value, currentScheduleInputsText.value,
    currentEventKey.value, currentEventEnabled.value, currentMaxRetries.value, currentRetryIntervalSec.value, currentTimeoutSec.value],
}))
const dirty = computed(() => Boolean(currentDefId.value && saved.value && saved.value !== draft.value))

const leaveOpen = ref(false)
let chooseLeave: ((action: string) => void) | null = null
function resolveLeave(action: string) {
  leaveOpen.value = false
  chooseLeave?.(action)
  chooseLeave = null
}
async function allowLeave() {
  if (!dirty.value) return true
  if (chooseLeave || busy.value) return false
  leaveOpen.value = true
  const action = await new Promise<string>(resolve => { chooseLeave = resolve })
  if (action === 'save') return !!(await saveDraft()) && !dirty.value
  return action === 'discard'
}
function beforeUnload(event: BeforeUnloadEvent) {
  if (!dirty.value) return
  event.preventDefault()
  event.returnValue = ''
}
onBeforeRouteLeave(() => allowLeave())
onBeforeRouteUpdate(async (to, from) => {
  if (to.query.defId === from.query.defId || Number(to.query.defId) === currentDefId.value) return true
  if (!currentDefId.value && !to.query.defId) return true
  if (locked.value || !await allowLeave()) return false
  if (!to.query.defId) {
    clearDef()
    return true
  }
  return selectDef(Number(to.query.defId))
})
onBeforeUnmount(() => {
  window.removeEventListener('beforeunload', beforeUnload)
  window.removeEventListener('keydown', exitFocus)
  runAbort?.abort()
})

async function selectDef(id: number) {
  busy.value = true
  try {
    await loadDef(id)
    activeTab.value = 'canvas'
    return true
  } catch (e: any) {
    ElMessage.error(e?.message || '工作流加载失败')
    return false
  } finally {
    busy.value = false
  }
}
function clearDefRoute() {
  return router.replace({ query: { ...route.query, defId: undefined } })
}

// 保存草稿：校验名称与调度输入 JSON 后，将当前画布图定义及调度/容错配置 POST 到 /api/workflow/defs
// silent=true 时不弹出成功提示（供发布、调度保存等内部调用复用）
async function saveDraft(silent = false): Promise<number | null> {
  if (!currentDefId.value) {
    ElMessage.warning('请先新建工作流')
    return null
  }
  if (!currentDefName.value.trim()) {
    ElMessage.warning('请填写工作流名称')
    return null
  }
  let scheduleInputs: any = {}
  if (currentScheduleInputsText.value.trim()) {
    try {
      scheduleInputs = JSON.parse(currentScheduleInputsText.value)
      if (typeof scheduleInputs !== 'object' || Array.isArray(scheduleInputs) || scheduleInputs === null) throw new Error('not object')
    } catch {
      ElMessage.error('定时调度默认输入必须是合法 JSON 对象')
      return null
    }
  }
  busy.value = true
  try {
    const snapshot = draft.value
    const d = await http.post('/api/workflow/defs', {
      id: currentDefId.value,
      name: currentDefName.value.trim(),
      type: currentDefType.value,
      desc: currentDefDesc.value,
      graph: buildGraph(),
      scheduleCron: currentScheduleCron.value,
      scheduleEnabled: currentScheduleEnabled.value,
      scheduleInputs,
      eventKey: currentEventKey.value,
      eventEnabled: currentEventEnabled.value,
      maxRetries: currentMaxRetries.value,
      retryIntervalSec: currentRetryIntervalSec.value,
      timeoutSec: currentTimeoutSec.value,
    })
    saved.value = snapshot
    loadBindings(d)
    await loadDefs()
    if (!silent) ElMessage.success('草稿已保存')
    return d.id
  } catch (e: any) {
    ElMessage.error(e?.message || '保存草稿失败')
    return null
  } finally {
    busy.value = false
  }
}

// 校验当前画布图定义：调用 /api/workflow/validate，结果在弹窗中展示错误列表
async function validateCurrent() {
  if (!currentDefId.value) return
  busy.value = true
  try {
    const res = await http.post('/api/workflow/validate', { definition: buildGraph() })
    validateResult.value = res
    validateModal.value = true
  } catch (e: any) {
    ElMessage.error(e?.message || '校验失败')
  } finally {
    busy.value = false
  }
}

// 仅发布和绑定到指定智能体共用一个发布入口，重试同一请求时复用请求标识。
const publishOpen = ref(false)
const publish = reactive<{ action: 'create' | 'update' | 'none'; name: string; target: number | null | '' }>({
  action: 'none', name: '', target: '',
})
let publishAttempt = { signature: '', id: '' }
function openPublish() {
  if (!currentDefId.value || locked.value) return
  publish.action = references.value.length ? 'update' : 'none'
  publish.target = references.value.length === 1 ? references.value[0].id : references.value.length ? '' : null
  publish.name = currentDefName.value.replace(/工作流$/, '') + '智能体'
  publishOpen.value = true
}
function readyToRun() {
  const invalid = nodes.value.find(n => n.data.kind === 'ontology' && n.data.config.mode === 'related' && !n.data.config.objectTypes?.length)
  if (!invalid) return true
  ElMessage.warning('请为「' + invalid.data.label + '」至少选择一种查询对象')
  return false
}
async function publishCurrent() {
  if (!currentDefId.value || locked.value || !readyToRun()) return
  const savedId = await saveDraft(true)
  if (!savedId || dirty.value) return
  busy.value = true
  const body = {
    graph: buildGraph(), note: 'AI 工作台发布', agentAction: publish.action,
    agentId: publish.action === 'update' ? publish.target : undefined,
    agentName: publish.action === 'create' ? publish.name.trim() : undefined,
  }
  const signature = JSON.stringify([savedId, body])
  if (publishAttempt.signature !== signature) {
    publishAttempt = { signature, id: Array.from(crypto.getRandomValues(new Uint32Array(4))).join('-') }
  }
  try {
    const v = await http.post('/api/workflow/defs/' + savedId + '/publish', { ...body, requestId: publishAttempt.id })
    publishAttempt.signature = ''
    publishOpen.value = false
    ElMessage.success('已发布 ' + v.version + (v.agentId ? '，已关联「' + v.agentName + '」' : ''))
    try {
      // 只刷新版本与引用，不重置当前画布和试问上下文。
      const d = await http.get('/api/workflow/defs/' + savedId)
      loadBindings(d)
      await loadDefs()
    } catch {
      ElMessage.warning('发布成功，版本信息暂未更新。请刷新列表。')
    }
  } catch (e: any) {
    ElMessage.error(e?.message || '发布失败')
  } finally {
    busy.value = false
  }
}
function openAgentApp(id: number) {
  router.push({ path: '/agents', query: { agentId: String(id) } })
}
function loadBindings(d: any) {
  references.value = d.agents || []
  versions.value = d.versions || []
  draftChanged.value = !!d.draftChanged
  currentStatus.value = d.status || '草稿'
}


// 调度与容错
// 调度与容错配置弹窗的显隐状态及表单数据
const opsModal = ref(false)
const opsForm = reactive<any>({
  scheduleCron: '',
  scheduleEnabled: false,
  scheduleInputsText: '{}',
  nextRunAt: '',
  eventKey: '',
  eventEnabled: false,
  maxRetries: 0,
  retryIntervalSec: 5,
  timeoutSec: 0,
})

// 打开调度与容错弹窗：把当前工作流的调度/容错配置回填到表单
function openOpsModal() {
  Object.assign(opsForm, {
    scheduleCron: currentScheduleCron.value,
    scheduleEnabled: currentScheduleEnabled.value,
    scheduleInputsText: currentScheduleInputsText.value || '{}',
    nextRunAt: currentNextRunAt.value,
    eventKey: currentEventKey.value,
    eventEnabled: currentEventEnabled.value,
    maxRetries: currentMaxRetries.value,
    retryIntervalSec: currentRetryIntervalSec.value,
    timeoutSec: currentTimeoutSec.value,
  })
  opsModal.value = true
}

// 保存调度与容错配置：校验默认输入 JSON 后回写到当前状态，并调用 saveDraft 持久化
async function saveOps() {
  let parsed: any = {}
  if (opsForm.scheduleInputsText.trim()) {
    try {
      parsed = JSON.parse(opsForm.scheduleInputsText)
      if (typeof parsed !== 'object' || Array.isArray(parsed) || parsed === null) throw new Error('not object')
    } catch {
      ElMessage.error('定时调度默认输入必须是合法 JSON 对象')
      return
    }
  }
  currentScheduleCron.value = opsForm.scheduleCron
  currentScheduleEnabled.value = !!opsForm.scheduleEnabled
  currentScheduleInputsText.value = JSON.stringify(parsed, null, 2)
  currentEventKey.value = opsForm.eventKey
  currentEventEnabled.value = !!opsForm.eventEnabled
  currentMaxRetries.value = Number(opsForm.maxRetries || 0)
  currentRetryIntervalSec.value = Number(opsForm.retryIntervalSec || 5)
  currentTimeoutSec.value = Number(opsForm.timeoutSec || 0)
  const savedId = await saveDraft(true)
  if (savedId) {
    opsModal.value = false
    ElMessage.success('调度与容错配置已保存')
    currentNextRunAt.value = defs.value.find(d => d.id === savedId)?.nextRunAt || ''
  }
}

function clearDef() {
  focused.value = false
  nodeSearch.value = ''
  activeTab.value = 'canvas'
  currentDefId.value = null
  currentDefName.value = ''
  currentDefCode.value = ''
  currentDefDesc.value = ''
  saved.value = ''
  loadBindings({})
  loadGraph({})
  resetTrial()
}

async function removeCurrentDef() {
  if (!currentDefId.value || locked.value) return
  if (references.value.length) {
    ElMessage.warning('请先在业务智能体中更换或解除引用，再删除工作流。')
    return
  }
  try {
    await ElMessageBox.confirm('确认删除工作流「' + currentDefName.value + '」？未保存的更改和所有版本将一并删除，历史运行记录保留。', '删除确认', { type: 'warning' })
  } catch { return }
  busy.value = true
  try {
    await http.del('/api/workflow/defs/' + currentDefId.value)
    ElMessage.success('工作流已删除')
    clearDef()
    await clearDefRoute()
    await loadDefs()
    await loadStats()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  } finally {
    busy.value = false
  }
}

const newDefModal = ref(false)
const newDefForm = reactive({ name: '', desc: '' })
function openNewDefModal() {
  Object.assign(newDefForm, { name: '', desc: '' })
  newDefModal.value = true
}

async function submitNewDef() {
  if (!newDefForm.name.trim()) {
    ElMessage.warning('请填写工作流名称')
    return
  }
  if (locked.value || !await allowLeave()) return
  busy.value = true
  try {
    const graph = {
      nodes: [
        { id: 'start_1', type: 'start', label: '开始', position: { x: 80, y: 160 }, config: { description: '接收工作流输入' } },
        { id: 'end_1', type: 'end', label: '结束', position: { x: 520, y: 160 }, config: { description: '输出处理结果' } },
      ],
      edges: [{ id: 'e_start_end', source: 'start_1', target: 'end_1' }],
    }
    const d = await http.post('/api/workflow/defs', {
      name: newDefForm.name.trim(),
      type: '工作流',
      desc: newDefForm.desc,
      graph,
    })
    ElMessage.success('工作流已创建')
    newDefModal.value = false
    await loadDefs()
    search.value = ''
    await loadDef(d.id)
    await router.push({ path: '/workbench', query: { defId: String(d.id) } })
    activeTab.value = 'canvas'
    await loadStats()
  } catch (e: any) {
    ElMessage.error(e?.message || '创建失败')
  } finally {
    busy.value = false
  }
}

// 版本历史
// 版本历史弹窗状态
const versionsModal = ref(false)
function openVersionsModal() {
  versionsModal.value = true
}
// 将历史版本的图定义快照载入画布（仅载入不保存）
async function loadVersionGraph(v: any) {
  if (!Array.isArray(v?.graph?.nodes)) {
    ElMessage.warning('该版本没有图定义快照')
    return
  }
  if (!await allowLeave()) return
  resetTrial()
  loadGraph(v.graph)
  activeTab.value = 'canvas'
  versionsModal.value = false
  ElMessage.success(`已载入版本 ${v.version} 的图定义到画布（未保存）`)
}

// 校验结果弹窗
const validateModal = ref(false)
const validateResult = ref<any>(null)

// ==================== LLM 节点上下文装配与 Prompt 预览 ====================
// 收集指定 LLM 节点上游（祖先节点）中的知识检索 / 本体匹配 / Skill 节点，供配置面板展示
function llmContextSources(node: any) {
  if (!node) return []
  // 1. 构建入边映射并反向 BFS 找出全部祖先节点
  const incoming: Record<string, string[]> = {}
  edges.value.forEach((e: any) => {
    const src = String(e.source || '')
    const tgt = String(e.target || '')
    if (src && tgt) (incoming[tgt] ||= []).push(src)
  })
  const visited = new Set<string>()
  const stack = [String(node.id)]
  while (stack.length) {
    const cur = stack.pop() as string
    for (const p of incoming[cur] || []) {
      if (!visited.has(p)) {
        visited.add(p)
        stack.push(p)
      }
    }
  }
  const order = nodes.value.map((n: any) => n.id)
  const ids = Array.from(visited).sort((a, b) => order.indexOf(a) - order.indexOf(b))
  // 2. 过滤出可注入上下文的三类节点，并生成配置摘要
  const result: any[] = []
  for (const id of ids) {
    const n = nodes.value.find((x: any) => x.id === id)
    const kind = String(n?.data?.kind || '')
    if (!['kb', 'ontology', 'skill'].includes(kind)) continue
    const cfg = n?.data?.config || {}
    let kindLabel = kind === 'kb' ? '知识检索' : kind === 'ontology' ? '本体匹配' : 'Skill 注入'
    let summary = ''
    if (kind === 'kb') {
      const spaceIds: number[] = Array.isArray(cfg.spaceIds) ? cfg.spaceIds : []
      const names = spaceIds.map((sid) => kbSpaces.value.find((s: any) => Number(s.id) === Number(sid))?.name || `ID ${sid}`)
      summary = `知识库：${names.length ? names.join('、') : '智能体绑定 / 全部'} · TopK ${cfg.topK ?? 5} · 阈值 ${cfg.threshold ?? 0}`
    } else if (kind === 'ontology') {
      if (cfg.mode === 'sparql') {
        summary = '自定义 SPARQL 查询结果将自动转为上下文'
      } else {
        const codes: string[] = Array.isArray(cfg.objectTypes) ? cfg.objectTypes : []
        const names = codes.map((c) => ontologyObjects.value.find((o: any) => o.code === c)?.name || c)
        summary = `对象类型：${names.length ? names.join('、') : '全部对象类型'} · 关键词模板 ${cfg.keyword || '{{question}}'}`
      }
    } else {
      summary = '命中 Skill 的提示词将追加到 System Prompt'
    }
    result.push({ id, kind, kindLabel, label: n?.data?.label || kindLabel, summary })
  }
  return result
}

// 判断某个上游上下文节点是否启用注入：未配置 contextSources 时默认全部启用
function isContextSourceEnabled(node: any, sourceId: string) {
  const cfg = node?.data?.config || {}
  if (Array.isArray(cfg.contextSources)) return cfg.contextSources.includes(sourceId)
  return true
}

// 勾选/取消上游上下文节点：首次操作时把“默认全部启用”固化为显式 ID 数组
function toggleContextSource(node: any, sourceId: string, ev: any) {
  if (!node) return
  const cfg = node.data.config
  const allIds = llmContextSources(node).map((s) => s.id)
  const current = Array.isArray(cfg.contextSources) ? [...cfg.contextSources] : [...allIds]
  const checked = !!ev?.target?.checked
  const next = checked ? Array.from(new Set([...current, sourceId])) : current.filter((x) => x !== sourceId)
  // 按画布上游顺序保存，避免数组顺序抖动
  cfg.contextSources = allIds.filter((id) => next.includes(id))
}

// Prompt 预览弹窗状态
const promptPreviewModal = ref(false)
const promptPreviewLoading = ref(false)
const promptPreviewQuestion = ref('储能柜 PCS 变流器过温，请判断等级并派单。')
const promptPreviewTab = ref<'user' | 'system' | 'model'>('user')
const promptPreviewResult = ref<any>(null)

// 打开 Prompt 预览弹窗：优先取试运行输入中的 question，随后立即请求预览接口
function openPromptPreview() {
  if (!selectedNode.value || managedModel.value === null) return
  promptPreviewTab.value = 'user'
  promptPreviewResult.value = null
  try {
    const parsed = runInputsText.value.trim() ? JSON.parse(runInputsText.value) : null
    if (parsed?.question) promptPreviewQuestion.value = String(parsed.question)
  } catch {
    // 试运行输入不是合法 JSON 时忽略，沿用默认示例问题
  }
  promptPreviewModal.value = true
  runPromptPreview()
}

// 调用后端预览接口：按当前画布定义执行上游只读节点并返回模型最终输入
async function runPromptPreview() {
  if (!selectedNode.value) return
  promptPreviewLoading.value = true
  try {
    // 不再把全局启用 Skills 全部塞进 inputs，工作流仅通过 Skill 节点绑定的 skillIds 精确匹配
    const res = await http.post('/api/workflow/preview', {
      definition: buildGraph(),
      nodeId: selectedNode.value.id,
      inputs: {
        question: promptPreviewQuestion.value || '请分析当前告警并给出处置建议',
      },
    })
    promptPreviewResult.value = res
  } catch (e: any) {
    ElMessage.error(e?.message || 'Prompt 预览失败')
  } finally {
    promptPreviewLoading.value = false
  }
}

// 模型来源枚举转中文说明
function promptPreviewModelSource(source: string) {
  if (source === 'managed') return 'MiniMax（服务端托管）'
  if (source === 'node') return '节点单独指定'
  if (source === 'agent') return '智能体 / 请求指定'
  return '全局默认'
}

// ==================== 试运行 ====================
// 试运行弹窗状态、输入 JSON 文本、流式运行标记、实时日志列表与日志容器引用
const runModal = ref(false)
const runInputsText = ref('{\n  "question": ""\n}')
const runStreaming = ref(false)
const runLogs = ref<Array<{ text: string; type: string }>>([])
const runLogEl = ref<HTMLElement | null>(null)
let runAbort: AbortController | null = null

// 日志容器滚动到底部，保证最新 SSE 日志可见
function scrollRunLog() {
  nextTick(() => {
    if (runLogEl.value) runLogEl.value.scrollTop = runLogEl.value.scrollHeight
  })
}

// 试问历史仅保留在当前工作流页面，不写入已发布智能体的会话。
const trialOpen = ref(false)
const turns = ref<any[]>([])
const question = ref('')
function resetTrial() {
  turns.value = []
  question.value = ''
  runLogs.value = []
  logsOpen.value = false
}
function openTrial(text = '') {
  if (text) question.value = text
  trialOpen.value = true
}
function stopTrial() {
  runAbort?.abort()
}
function openRunModal() {
  trialOpen.value = false
  runModal.value = true
}
function startRun() {
  let inputs: any
  try {
    inputs = runInputsText.value.trim() ? JSON.parse(runInputsText.value) : {}
    if (!inputs || typeof inputs !== 'object' || Array.isArray(inputs)) throw new Error()
  } catch {
    ElMessage.error('运行输入必须是合法的 JSON 对象')
    return
  }
  if (!readyToRun()) return
  runModal.value = false
  logsOpen.value = true
  executeDraft(inputs, false)
}

function sendQuestion(text: string) {
  if (!readyToRun() || locked.value || !text) return
  const history = turns.value.filter(t => !t.error && !t.stopped && t.content && !t.pending)
    .slice(-3).flatMap(t => [
      { role: 'user', content: t.question },
      { role: 'assistant', content: t.content, ontologyCodes: t.ontologyCodes },
    ])
  question.value = ''
  executeDraft({ question: text, history }, true)
}

async function executeDraft(inputs: any, chat: boolean) {
  if (locked.value) return
  const turn = chat ? reactive({
    question: inputs.question, role: 'assistant', content: '', streaming: true,
    sources: [] as any[], logs: [] as any[], error: '', stopped: false,
  }) : null
  if (turn) turns.value.push(turn)
  runStreaming.value = true
  runAbort = new AbortController()
  resetNodeStatus()
  activeTab.value = 'canvas'
  try {
    await consumeStream('/api/workflow/run',
      { defId: currentDefId.value, definition: buildGraph(), inputs, triggerType: '手动触发' },
      'run', runAbort.signal, turn)
  } finally {
    runStreaming.value = false
    runAbort = null
  }
}

function collectSource(turn: any, event: any) {
  if (event?.name !== 'node_end' || event.output?.mode !== 'related') return
  const item = event.output
  turn.sources.push({ evidence: item.evidence, status: item.status, count: item.count, answer: item.answer })
  const codes = Array.isArray(item.nodes) ? item.nodes.map((n: any) => n.code).filter(Boolean) : []
  if (item.status === 'ok' && codes.length && codes.length === item.count) turn.ontologyCodes = codes
}

// ==================== 流式事件统一处理 ====================
// 当前正在流式接收的目标：run 试运行 / resume 人工审核恢复 / 空
const streamingTarget = ref<'' | 'run' | 'resume'>('')

// 根据流式目标返回对应的日志数组引用（试运行日志 / 审核恢复日志）
function logsRef(target: 'run' | 'resume') {
  return target === 'run' ? runLogs : resumeLogs
}

// 追加一条流式日志到指定目标的日志列表，试运行日志会自动滚动到底部
function pushLog(target: 'run' | 'resume', text: string, type = '') {
  const arr = logsRef(target).value
  arr.push({ text, type })
  if (target === 'run') scrollRunLog()
}

// 处理 SSE tool 事件：更新节点运行状态（running/completed/failed），并把节点开始/结束、等待审核、工具调用等日志写入日志区
function handleToolEvent(data: any, target: 'run' | 'resume') {
  if (!data) return
  const name = data.name
  if (name === 'node_start') {
    if (data.node_id) setNodeStatus(data.node_id, 'running')
    pushLog(target, `▸ [${data.node_type || ''}] ${data.label || data.node_id} 开始执行`)
  } else if (name === 'node_end') {
    const failed = data.status === 'failed'
    if (data.node_id) setNodeStatus(data.node_id, failed ? 'failed' : 'completed')
    const errMsg = data.error?.message ? ` · ${data.error.message}` : ''
    pushLog(target, `${failed ? '✗' : '✓'} [${data.node_type || ''}] ${data.label || data.node_id} ${failed ? '失败' : '完成'} · ${data.elapsed_ms ?? 0}ms${errMsg}`, failed ? 'err' : '')
  } else if (name === 'approval' || data.status === 'waiting_approval') {
    if (data.node_id) setNodeStatus(data.node_id, 'running')
    pushLog(target, `⏸ 等待人工审核：${data.message || '请审核工作流执行结果'}`, 'warn')
  } else if (data.displayName || data.toolType) {
    const statusText = data.status === 'completed' ? '完成' : data.status === 'failed' ? '失败' : '执行中'
    const errMsg = data.error ? ` · ${data.error}` : ''
    pushLog(target, `· 工具 [${data.toolType || ''}] ${data.displayName || name} ${statusText}${errMsg}`, data.status === 'failed' ? 'err' : '')
  }
}

// 统一消费工作流 SSE 流：依次处理 start / delta / tool / end / error 事件，
// 流结束后根据结束状态给出提示，刷新运行记录、审核列表与统计，并加载最新运行详情
async function consumeStream(url: string, body: any, target: 'run' | 'resume', signal?: AbortSignal, turn?: any) {
  logsRef(target).value = []
  if (turn) turn.logs = runLogs.value
  streamingTarget.value = target
  let endInfo: any = null
  let errInfo: any = null
  try {
    await sseRequest(
      url,
      body,
      (event, data) => {
        if (event === 'start') {
          pushLog(target, `▶ 工作流开始执行${data?.mode === 'resume' ? '（恢复检查点）' : ''} · ${data?.run_id || ''}`)
        } else if (event === 'delta') {
          const content = data?.content || ''
          if (!content) return
          if (turn) turn.content += content
          const arr = logsRef(target).value
          const last = arr[arr.length - 1]
          if (last && last.type === 'delta') last.text += content
          else arr.push({ text: content, type: 'delta' })
          if (target === 'run') scrollRunLog()
        } else if (event === 'reasoning') {
          // 模型思考过程增量：单独累积为 reasoning 日志，与正文区分展示
          const content = data?.content || ''
          if (!content) return
          const arr = logsRef(target).value
          const last = arr[arr.length - 1]
          if (last && last.type === 'reasoning') last.text += content
          else arr.push({ text: '思考过程：' + content, type: 'reasoning' })
          if (target === 'run') scrollRunLog()
        } else if (event === 'tool') {
          if (turn) collectSource(turn, data)
          handleToolEvent(data, target)
        } else if (event === 'end') {
          endInfo = data
          if (data?.status === 'pending_approval') {
            pushLog(target, `⏸ 流程已暂停，等待人工审核 · 运行编号 ${data?.runCode || data?.run_id || ''}`, 'warn')
          } else if (data?.status === 'rejected') {
            pushLog(target, `✗ 人工审核驳回，流程已终止 · 运行编号 ${data?.runCode || ''}`, 'warn')
          } else {
            pushLog(target, `✔ 流程结束：${data?.status || 'completed'} · 运行编号 ${data?.runCode || data?.run_id || ''} · 耗时 ${data?.elapsedMs ?? '—'} ms`, '')
          }
        } else if (event === 'error') {
          errInfo = data
          pushLog(target, `✗ 执行失败：${data?.message || '未知错误'}（错误码 ${data?.code ?? '—'}）`, 'err')
        }
      },
      signal,
    )
  } catch (e: any) {
    if (e?.name !== 'AbortError') {
      errInfo = { message: e?.message || '请求失败' }
      pushLog(target, `✗ ${errInfo.message}`, 'err')
    }
  } finally {
    streamingTarget.value = ''
    if (!endInfo && !errInfo && !signal?.aborted) {
      errInfo = { message: '连接中断，未收到工作流结束事件。请先核对运行记录。' }
      pushLog(target, errInfo.message, 'err')
    }
    if (turn) {
      turn.streaming = false
      if (signal?.aborted) turn.stopped = true
      else if (errInfo) turn.error = errInfo.message || '工作流执行失败'
      else if (endInfo?.status === 'pending_approval') {
        turn.pending = true
        turn.content = '等待人工审核，请到人工审核页处理。'
      } else if (endInfo?.status === 'failed' || endInfo?.status === 'rejected') {
        turn.error = endInfo?.message || '流程未完成，请查看日志'
      } else {
        const result = endInfo?.output?.content || endInfo?.output?.result || endInfo?.content
        if (typeof result === 'string' && result.trim()) turn.content = result
        if (!turn.content) turn.error = '没有收到回答，请检查结束节点和运行日志。'
      }
    }
    if (endInfo?.status === 'pending_approval') {
      ElMessage.warning('流程已暂停，请前往「人工审核」处理待办')
    } else if (errInfo) {
      ElMessage.error(errInfo.message || '工作流执行失败')
    } else if (endInfo?.status === 'rejected') {
      ElMessage.info('审核已驳回，流程终止')
    } else if (endInfo && !turn) {
      ElMessage.success('工作流执行完成')
    }
    await Promise.allSettled([loadRuns(), loadApprovals(), loadStats()])
    if (target === 'run' && endInfo?.runId) {
      selectedRunId.value = endInfo.runId
      await loadRunDetail(endInfo.runId).catch(() => undefined)
    } else if (target === 'resume' && selectedRunId.value) {
      await loadRunDetail(selectedRunId.value).catch(() => undefined)
    }
    if (endInfo?.runId && endInfo?.status === 'pending_approval') {
      trialOpen.value = false
      activeTab.value = 'approvals'
    }
  }
}

// ==================== 运行记录 ====================
// 运行记录列表、工作流筛选条件、当前查看的运行详情与选中运行 ID
const runs = ref<any[]>([])
const runFilterDefId = ref('')
const selectedRunDetail = ref<any>(null)
const selectedRunId = ref<number | null>(null)

// 运行状态映射为标签颜色 class（成功绿 / 运行中蓝 / 待审核或部分成功黄 / 失败或驳回红 / 其他灰）
function runStatusClass(s: string) {
  if (s === '成功') return 'green'
  if (s === '运行中') return 'blue'
  if (s === '待审核' || s === '部分成功') return 'yellow'
  if (s === '失败' || s === '已驳回') return 'red'
  return 'gray'
}

// 根据工作流定义 ID 解析工作流名称，找不到时回退为 #ID
function defName(defId: any) {
  const d = defs.value.find((x) => x.id === Number(defId))
  return d ? d.name : defId ? `#${defId}` : '—'
}

// 拉取运行记录（最多 50 条），可按工作流定义 ID 过滤
async function loadRuns() {
  const params: any = { limit: 50 }
  if (runFilterDefId.value) params.defId = runFilterDefId.value
  runs.value = (await http.get('/api/workflow/runs', params)) || []
}

// 加载运行详情：包含输入/输出、关联审核记录、节点执行明细（nodeRuns）
async function loadRunDetail(id: number) {
  try {
    selectedRunId.value = id
    selectedRunDetail.value = await http.get(`/api/workflow/runs/${id}`)
  } catch (e: any) {
    ElMessage.error(e?.message || '运行详情加载失败')
  }
}

// 将对象格式化为缩进 JSON 字符串用于展示，序列化失败时回退为字符串
function pretty(obj: any) {
  try {
    return JSON.stringify(obj ?? {}, null, 2)
  } catch {
    return String(obj)
  }
}

// 运行详情中的节点耗时横向柱状图配置：失败节点标红，其余为紫色，标签显示毫秒数
const nodeChartOption = computed(() => {
  const list = selectedRunDetail.value?.nodeRuns || []
  return {
    // 节点名由用户填写。将悬浮提示绘制在画布中，避免把名称作为 HTML 插入页面。
    tooltip: { renderMode: 'richText', trigger: 'axis', axisPointer: { type: 'shadow' }, formatter: (p: any) => `${p[0]?.name}: ${p[0]?.value} ms` },
    grid: { left: 112, right: 60, top: 10, bottom: 24 },
    xAxis: { type: 'value', splitLine: { lineStyle: { color: '#F2F0F8' } }, axisLabel: { fontSize: 10.5, color: '#8A94A6' } },
    yAxis: { type: 'category', data: list.map((n: any) => n.nodeLabel || n.nodeId), axisLine: { show: false }, axisTick: { show: false }, axisLabel: { fontSize: 11, color: '#5A6675' } },
    series: [
      {
        type: 'bar',
        barWidth: 13,
        label: { show: true, position: 'right', fontSize: 10.5, color: '#5A6675', formatter: '{c} ms' },
        data: list.map((n: any) => ({
          value: Number(n.elapsedMs || 0),
          itemStyle: { color: n.status === 'failed' ? '#E5484D' : '#7C5CFC', borderRadius: [0, 6, 6, 0] },
        })),
      },
    ],
  }
})

// ==================== 人工审核 ====================
// 人工审核列表、状态筛选条件、恢复执行弹窗与流式日志、当前选中的审核记录
const approvals = ref<any[]>([])
const approvalStatusFilter = ref(openApprovals.value ? '待审核' : '')
const resumeModal = ref(false)
const resumeStreaming = ref(false)
const resumeLogs = ref<Array<{ text: string; type: string }>>([])
const selectedApproval = ref<any>(null)

// 拉取人工审核记录，可按状态（待审核/已通过/已驳回）筛选
async function loadApprovals() {
  const params: any = {}
  if (approvalStatusFilter.value) params.status = approvalStatusFilter.value
  approvals.value = (await http.get('/api/workflow/approvals', params)) || []
}

// 处理人工审核：弹窗填写审核意见后，以 SSE 调用 /api/workflow/approvals/{id}/resume 恢复工作流执行，
// 执行日志在恢复弹窗中实时展示，结束后更新审核记录状态
async function handleApproval(a: any, approved: boolean) {
  if (managedModel.value === null) return
  const notice = managedModel.value ? ` 后续模型节点使用 ${managedModel.value}，请仅提交公开示例。` : ''
  let comment = ''
  try {
    const res = await ElMessageBox.prompt(
      approved ? `确认通过审核「${a.nodeLabel || a.nodeId}」？通过后流程将继续执行后续节点。${notice}` : `确认驳回审核「${a.nodeLabel || a.nodeId}」？驳回后流程将终止。`,
      approved ? '审核通过' : '审核驳回',
      {
        confirmButtonText: approved ? '确认通过' : '确认驳回',
        cancelButtonText: '取消',
        inputPlaceholder: '审核意见（可选）',
        inputValue: '',
        type: approved ? 'info' : 'warning',
      },
    )
    comment = (res as any)?.value || ''
  } catch {
    return
  }
  selectedApproval.value = a
  resumeLogs.value = []
  resumeModal.value = true
  resumeStreaming.value = true
  try {
    await consumeStream(`/api/workflow/approvals/${a.id}/resume`, { approved, comment, reviewer: '' }, 'resume')
    const latest = approvals.value.find((x) => x.id === a.id)
    if (latest) selectedApproval.value = latest
  } finally {
    resumeStreaming.value = false
  }
}

// ==================== 工具与模型 ====================
// 工具 / MCP 服务 / Skills / 模型配置列表及当前正在测试项的标识
const tools = ref<any[]>([])
const mcps = ref<any[]>([])
const skills = ref<any[]>([])
const models = ref<any[]>([])
// 本体对象类型列表：供“本体匹配”节点勾选要匹配的本体对象（code/name）
const ontologyObjects = ref<any[]>([])
// 知识库空间列表：供“知识检索”节点勾选要检索的知识库（id/name）
const kbSpaces = ref<any[]>([])
const testingId = ref('')
// 事件触发 API Key 弹窗状态：在调度弹窗内打开，绑定当前事件标识
const eventKeyModal = ref(false)
function openEventKeyModal() {
  if (!opsForm.eventKey) return ElMessage.warning('请先填写事件触发标识')
  eventKeyModal.value = true
}

// 并行加载智能体相关元数据（工具、MCP、Skills、模型）、本体对象类型与知识库列表，单项失败不影响其他项
async function loadAgentMeta() {
  const [t, m, s, mo, oo, ks] = await Promise.allSettled([
    http.get('/api/agent/tools'),
    (JSON.parse(localStorage.getItem('ontology_user') || '{}')?.roleCode === 'readonly' ? Promise.resolve([]) : http.get('/api/agent/mcps')),
    http.get('/api/agent/skills'),
    (JSON.parse(localStorage.getItem('ontology_user') || '{}')?.roleCode === 'readonly' ? Promise.resolve([]) : http.get('/api/agent/models')),
    http.get('/api/ontology/objects'),
    http.get('/api/kb/spaces'),
  ])
  if (t.status === 'fulfilled') tools.value = t.value || []
  if (m.status === 'fulfilled') mcps.value = m.value || []
  if (s.status === 'fulfilled') skills.value = s.value || []
  if (mo.status === 'fulfilled') models.value = mo.value || []
  if (oo.status === 'fulfilled') ontologyObjects.value = oo.value || []
  if (ks.status === 'fulfilled') kbSpaces.value = ks.value || []
}

// 自建工具下拉选项：启用且类型为 HTTP 的工具，工具节点以 tool:<id> 引用（P1-01/T22）
const customTools = computed(() => tools.value.filter((t) => t.on && t.toolType === 'HTTP'))

// 工具
// 工具弹窗状态与表单（id=0 表示新增）；toolType=HTTP 时使用 endpoint/method/headers 等字段
const toolModal = ref(false)
const toolForm = reactive<any>({
  id: 0, name: '', cat: '数据库', desc: '', conn: '', perms: '只读', limit: '', on: true,
  toolType: 'BUILTIN', endpoint: '', method: 'GET', headers: '', bodyTemplate: '',
  paramsSchema: '', authType: 'none', authValue: '', timeoutMs: 10000,
})
// 打开工具弹窗：传入 t 为编辑（回填字段，鉴权值不回显），否则新增
function openToolModal(t?: any) {
  Object.assign(toolForm, {
    id: t?.id || 0, name: t?.name || '', cat: t?.cat || '数据库', desc: t?.desc || '',
    conn: t?.conn || '', perms: t?.perms || '只读', limit: t?.limit || '', on: t ? !!t.on : true,
    toolType: t?.toolType || 'BUILTIN', endpoint: t?.endpoint || '', method: t?.method || 'GET',
    headers: t?.headers || '', bodyTemplate: t?.bodyTemplate || '', paramsSchema: t?.paramsSchema || '',
    authType: t?.authType || 'none', authValue: '', timeoutMs: t?.timeoutMs || 10000,
  })
  toolModal.value = true
}
// 保存工具：有 id 走 PUT 更新，否则 POST 新增，成功后重新加载元数据
async function submitTool() {
  if (!toolForm.name.trim()) return ElMessage.warning('请填写工具名称')
  if (toolForm.toolType === 'HTTP') {
    if (!toolForm.endpoint.trim()) return ElMessage.warning('请填写请求地址')
    if (!/^https?:\/\//i.test(toolForm.endpoint.trim())) return ElMessage.warning('请求地址必须以 http:// 或 https:// 开头')
  }
  busy.value = true
  try {
    // 更新时鉴权值留空表示保留原值（后端 COALESCE 处理）
    if (toolForm.id) await http.put(`/api/agent/tools/${toolForm.id}`, { ...toolForm })
    else await http.post('/api/agent/tools', { ...toolForm })
    ElMessage.success('工具已保存')
    toolModal.value = false
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}
// 切换工具启用/停用状态
async function toggleTool(t: any) {
  try {
    await http.post(`/api/agent/tools/${t.id}/toggle`, {})
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '操作失败')
  }
}
// 删除工具（二次确认后调用删除接口并刷新列表）
async function removeTool(t: any) {
  try {
    await ElMessageBox.confirm(`确认删除工具「${t.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/agent/tools/${t.id}`)
    ElMessage.success('已删除')
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// MCP
// MCP 弹窗状态与表单，编辑时不回填密钥
const mcpModal = ref(false)
const mcpForm = reactive<any>({ id: 0, name: '', desc: '', trans: 'SSE', endpoint: '', auth: '无需鉴权', secret: '', tools: '' })
// 打开 MCP 弹窗：传入 m 为编辑，否则新增
function openMcpModal(m?: any) {
  Object.assign(mcpForm, { id: m?.id || 0, name: m?.name || '', desc: m?.desc || '', trans: m?.trans || 'SSE', endpoint: m?.endpoint || '', auth: m?.auth || '无需鉴权', secret: '', tools: m?.tools || '' })
  mcpModal.value = true
}
// 保存 MCP 服务：有 id 走 PUT 更新，否则 POST 新增
async function submitMcp() {
  if (!mcpForm.name.trim()) return ElMessage.warning('请填写 MCP 服务名称')
  busy.value = true
  try {
    if (mcpForm.id) await http.put(`/api/agent/mcps/${mcpForm.id}`, { ...mcpForm })
    else await http.post('/api/agent/mcps', { ...mcpForm })
    ElMessage.success('MCP 服务已保存')
    mcpModal.value = false
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}
// 测试 MCP 服务连接：调用测试接口并按返回结果提示成功/失败，随后刷新列表获取最新连接状态
async function testMcp(m: any) {
  testingId.value = 'mcp-' + m.id
  try {
    const res = await http.post(`/api/agent/mcps/${m.id}/test`, {})
    if (res?.ok) ElMessage.success(res.message || '连接测试通过')
    else ElMessage.warning(res?.message || '连接测试失败')
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '测试失败')
  } finally {
    testingId.value = ''
  }
}
// 删除 MCP 服务（二次确认后调用删除接口并刷新列表）
async function removeMcp(m: any) {
  try {
    await ElMessageBox.confirm(`确认删除 MCP 服务「${m.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/agent/mcps/${m.id}`)
    ElMessage.success('已删除')
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// Skill
// Skill 弹窗状态与表单（id=0 表示新增；priority 为排序优先级，minScore 留空表示使用默认阈值 1.2）
const skillModal = ref(false)
const skillForm = reactive<any>({ id: 0, name: '', desc: '', trigger: '', prompt: '', tools: '', on: true, priority: 0, minScore: '' })
// 打开 Skill 弹窗：传入 s 为编辑，否则新增
function openSkillModal(s?: any) {
  Object.assign(skillForm, {
    id: s?.id || 0,
    name: s?.name || '',
    desc: s?.desc || '',
    trigger: s?.trigger || '',
    prompt: s?.prompt || '',
    tools: s?.tools || '',
    on: s ? !!s.on : true,
    priority: s?.priority ?? 0,
    minScore: s?.minScore ?? '',
  })
  skillModal.value = true
}
// 保存 Skill：有 id 走 PUT 更新，否则 POST 新增；minScore 空值转为 null 交由后端使用默认阈值
async function submitSkill() {
  if (!skillForm.name.trim()) return ElMessage.warning('请填写 Skill 名称')
  busy.value = true
  try {
    const payload = {
      ...skillForm,
      priority: Number(skillForm.priority) || 0,
      minScore: skillForm.minScore === '' || skillForm.minScore === null ? null : Number(skillForm.minScore),
    }
    if (skillForm.id) await http.put(`/api/agent/skills/${skillForm.id}`, payload)
    else await http.post('/api/agent/skills', payload)
    ElMessage.success('Skill 已保存')
    skillModal.value = false
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}
// Skill 匹配测试弹窗：输入问题并选择候选 Skill，查看命中结果与逐 Skill 诊断明细
const skillTestModal = ref(false)
const skillTestBusy = ref(false)
const skillTestForm = reactive<any>({ question: '', skillIds: [], maxHits: '', minScore: '' })
const skillTestResult = ref<any>(null)
// 打开测试弹窗：重置表单与上次结果
function openSkillTest() {
  Object.assign(skillTestForm, { question: '', skillIds: [], maxHits: '', minScore: '' })
  skillTestResult.value = null
  skillTestModal.value = true
}
// 未命中原因码转中文说明，便于在诊断表中阅读
function skillTestReason(reason: string) {
  const map: Record<string, string> = {
    '': '命中',
    disabled: 'Skill 已禁用',
    none: '被 none 条件排除',
    all: '缺少 all 条件',
    no_evidence: '未命中任何触发词/正则',
    threshold: '分数低于阈值',
    topk: '未进入 TopK 或被冲突收敛',
  }
  return map[reason] || reason || '—'
}
// 执行匹配测试：调用后端测试接口（后端转发 ai-service 规则匹配，不调用大模型）
async function runSkillTest() {
  if (!skillTestForm.question.trim()) return ElMessage.warning('请输入测试问题')
  skillTestBusy.value = true
  try {
    const payload: any = { question: skillTestForm.question }
    // 未勾选 Skill 时不传 skillIds，后端默认使用全部已启用 Skill
    if (skillTestForm.skillIds.length) payload.skillIds = skillTestForm.skillIds
    if (skillTestForm.maxHits !== '' && skillTestForm.maxHits !== null) payload.maxHits = Number(skillTestForm.maxHits)
    if (skillTestForm.minScore !== '' && skillTestForm.minScore !== null) payload.minScore = Number(skillTestForm.minScore)
    skillTestResult.value = await http.post('/api/agent/skills/test-match', payload)
  } catch (e: any) {
    ElMessage.error(e?.message || '测试失败')
  } finally {
    skillTestBusy.value = false
  }
}
// 切换 Skill 启用/停用状态
async function toggleSkill(s: any) {
  try {
    await http.post(`/api/agent/skills/${s.id}/toggle`, {})
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '操作失败')
  }
}
// 删除 Skill（二次确认后调用删除接口并刷新列表）
async function removeSkill(s: any) {
  try {
    await ElMessageBox.confirm(`确认删除 Skill「${s.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/agent/skills/${s.id}`)
    ElMessage.success('已删除')
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 模型
// 模型弹窗状态与表单，编辑时不回填密钥
const modelModal = ref(false)
const modelForm = reactive<any>({ id: 0, name: '', desc: '', role: '备用', provider: '', endpoint: '', key: '', temp: '0.3', ctx: '32K' })
// 打开模型弹窗：传入 m 为编辑，否则新增
function openModelModal(m?: any) {
  Object.assign(modelForm, { id: m?.id || 0, name: m?.name || '', desc: m?.desc || '', role: m?.role || '备用', provider: m?.provider || '', endpoint: m?.endpoint || '', key: '', temp: m?.temp ?? '0.3', ctx: m?.ctx || '32K' })
  modelModal.value = true
}
// 保存模型配置：有 id 走 PUT 更新，否则 POST 新增
async function submitModel() {
  if (!modelForm.name.trim()) return ElMessage.warning('请填写模型名称')
  busy.value = true
  try {
    if (modelForm.id) await http.put(`/api/agent/models/${modelForm.id}`, { ...modelForm })
    else await http.post('/api/agent/models', { ...modelForm })
    ElMessage.success('模型配置已保存')
    modelModal.value = false
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}
// 测试模型连通性：调用测试接口并按返回结果提示成功/失败
async function testModel(m: any) {
  testingId.value = 'model-' + m.id
  try {
    const res = await http.post(`/api/agent/models/${m.id}/test`, {})
    if (res?.ok) ElMessage.success(res.message || '模型测试通过')
    else ElMessage.warning(res?.message || '模型测试失败')
  } catch (e: any) {
    ElMessage.error(e?.message || '测试失败')
  } finally {
    testingId.value = ''
  }
}
// 删除模型配置（二次确认后调用删除接口并刷新列表）
async function removeModel(m: any) {
  try {
    await ElMessageBox.confirm(`确认删除模型配置「${m.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/agent/models/${m.id}`)
    ElMessage.success('已删除')
    await loadAgentMeta()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// ==================== 初始化 / 刷新 ====================
// 加载顶部 KPI 统计数据
async function loadStats() {
  stats.value = (await http.get('/api/workflow/stats')) || {}
}

// 切换页签并按需懒加载对应数据（运行记录 / 人工审核 / 工具与模型）
function switchTab(tab: string) {
  activeTab.value = tab
  if (tab === 'runs') loadRuns()
  if (tab === 'approvals') loadApprovals()
  if (tab === 'meta') loadAgentMeta()
}

// 全局刷新：重新加载定义列表、当前工作流详情，并并行刷新运行记录/审核/统计/元数据
async function refreshAll(initial = false) {
  if (locked.value || !await allowLeave()) return
  busy.value = true
  try {
    if (!initial) await loadModel()
    await loadDefs()
    if (route.query.defId) {
      const target = Number(route.query.defId)
      if (defs.value.some(d => d.id === target)) {
        await loadDef(target)
      } else {
        ElMessage.warning('当前工作流不存在，已刷新列表')
        clearDef()
        await clearDefRoute()
      }
    }
    await Promise.allSettled([loadRuns(), loadApprovals(), loadStats(), loadAgentMeta()])
    if (!initial) ElMessage.success('已刷新')
  } catch (e: any) {
    ElMessage.error(e?.message || '工作台加载失败，请检查后端服务')
  } finally {
    busy.value = false
  }
}

onMounted(() => {
  window.addEventListener('beforeunload', beforeUnload)
  window.addEventListener('keydown', exitFocus)
  refreshAll(true)
})

</script>

<style scoped>
.wb-canvas :deep(.vue-flow) {
  width: 100%;
  height: 100%;
}
.log-warn {
  color: #ffd08a;
}
.log-reasoning {
  color: #8a8f9c;
  font-style: italic;
}
:deep(.vue-flow__edge-path) {
  transition: stroke .15s;
}
:deep(.vue-flow__edge.selected .vue-flow__edge-path),
:deep(.vue-flow__edge:hover .vue-flow__edge-path) {
  stroke: var(--primary) !important;
}
.prompt-preview-box {
  white-space: pre-wrap;
  background: var(--surface-muted, #f7f7fb);
  border: 1px solid var(--border);
  border-radius: 6px;
  padding: 10px 12px;
  font-size: 12px;
  line-height: 1.7;
  max-height: 360px;
  overflow: auto;
  color: var(--text);
}
</style>

<style scoped src="../components/workbench/workbench.css"></style>
