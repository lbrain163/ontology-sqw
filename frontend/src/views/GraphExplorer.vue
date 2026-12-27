<template>
  <div class="page kg-page">
    <!-- 页面标题：对齐原型「知识图谱 · 探索工作台（概念层 + 实例层）」 -->
    <div class="page-title">
      知识图谱 · 探索工作台
      <span class="tag blue" style="vertical-align: middle; margin-left: 6px">概念层 + 实例层</span>
    </div>
    <div class="page-desc">
      概念图谱与实例探索整合在同一张画布：切换模式查看本体 Schema 或业务实体，拖节点、框选、拉线建关系；每条边都能回溯到本体定义。
    </div>

    <!-- 模式与操作栏：模式切换、添加节点、展开一度、适应画布、新增关系、SPARQL 查询、刷新 -->
    <div class="gw-modebar">
      <div class="gw-seg">
        <button :class="{ on: mode === 'concept' }" @click="switchMode('concept')">概念图谱</button>
        <button :class="{ on: mode === 'instance' }" @click="switchMode('instance')">实例探索</button>
      </div>
      <button class="btn btn-primary btn-sm" @click="openNodeModal">＋ 添加节点</button>
      <button class="btn btn-sm" @click="expandSelected">展开一度</button>
      <button class="btn btn-sm" @click="fitView">适应画布</button>
      <button class="btn btn-sm" @click="openEdgeModal">＋ 新增关系</button>
      <button class="btn btn-sm" @click="openSparql">SPARQL 查询</button>
      <button class="btn btn-sm" :disabled="loading" @click="loadGraph">{{ loading ? '加载中...' : '刷新' }}</button>
      <span class="gw-hint">拖节点 · 空白拖动画布 · 滚轮缩放 · Shift 框选 · 从节点右侧端口拖到另一节点建关系</span>
    </div>

    <!-- 筛选栏：概念模式按分类/关键词筛选；实例模式按关键词/对象类型/能源形态/展开层级筛选 -->
    <div class="filter-bar">
      <template v-if="mode === 'concept'">
        <label>概念分类</label>
        <select v-model="kindFilter" style="width: 132px">
          <option value="all">全部分类</option>
          <option v-for="c in conceptLegend" :key="c.label" :value="c.label">{{ c.label }}</option>
        </select>
        <label>概念搜索</label>
        <input
          ref="searchInputEl"
          v-model="searchText"
          class="txt"
          style="width: 180px"
          placeholder="对象 / 属性 / 关系"
          @keydown.enter="focusMatches"
        />
        <button class="btn btn-primary btn-sm" @click="focusMatches">定位</button>
        <button class="btn btn-sm" @click="resetView">重置</button>
      </template>
      <template v-else>
        <label>实体搜索</label>
        <input
          ref="searchInputEl"
          v-model="searchText"
          class="txt"
          style="width: 180px"
          placeholder="点位 / 设备 / 告警 / 工单"
          @keydown.enter="focusMatches"
        />
        <label>实体类型</label>
        <select v-model="typeFilter" style="width: 150px" @change="loadGraph">
          <option value="">全部类型</option>
          <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
        </select>
        <label>能源形态</label>
        <select v-model="energyFilter" style="width: 92px">
          <option value="all">全部</option>
          <option v-for="e in ENERGY_FORMS" :key="e" :value="e">{{ e }}</option>
        </select>
        <label>展开层级</label>
        <select v-model="depthFilter" style="width: 84px">
          <option value="1">一度</option>
          <option value="2">二度</option>
          <option value="9">全部</option>
        </select>
        <button class="btn btn-primary btn-sm" @click="focusMatches">定位</button>
        <button class="btn btn-sm" @click="resetView">重置</button>
      </template>
      <span style="flex: 1"></span>
      <span class="chip">节点 {{ nodeViews.length }}</span>
      <span class="chip">关系 {{ edgeViews.length }}</span>
      <span class="chip">图谱三元组 {{ formatNum(stats.triples) }}</span>
      <span v-if="mode === 'instance'" class="muted fs12">租户：{{ tenantLabel }}</span>
    </div>

    <!-- 主区域：左侧暗色 2.5D 图谱画布，右侧详情面板 -->
    <div class="gw-main">
      <!-- 注意：此处仅使用 gw-wrap，不复用全局 .graph-wrap（全局样式带 grid 两列布局，会把 SVG 挤压成窄列） -->
      <div ref="wrapEl" class="gw-wrap">
        <!-- SVG 画布：自定义 viewBox 平移/缩放，节点与边由数据驱动渲染 -->
        <svg
          ref="svgEl"
          class="gw-svg"
          :class="{ panning: panning }"
          :viewBox="viewBoxStr"
          preserveAspectRatio="xMidYMid meet"
          @pointerdown="onSvgPointerDown"
          @pointermove="onPointerMove"
          @pointerup="onPointerUp"
          @pointercancel="onPointerUp"
          @wheel.prevent="onWheel"
        >
          <!-- 滤镜与箭头标记：节点光晕 + 普通/路径两种箭头 -->
          <defs>
            <filter id="gwGlow" x="-90%" y="-90%" width="280%" height="280%">
              <feGaussianBlur stdDeviation="7" />
            </filter>
            <marker id="gwArrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="5.5" markerHeight="5.5" orient="auto-start-reverse">
              <path d="M0 0L10 5L0 10z" fill="#8FA0D8" />
            </marker>
            <marker id="gwArrowP" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse">
              <path d="M0 0L10 5L0 10z" fill="#FF6B6B" />
            </marker>
          </defs>

          <!-- 边：透明加粗命中路径用于点击选边，可见路径展示弧线与标签 -->
          <g v-for="e in edgeViews" :key="e.id">
            <path class="gw-edge-hit" :d="e.path" @pointerdown.stop @click.stop="selectEdge(e)" />
            <path
              class="gw-edge"
              :class="{ path: e.onPath, hl: e.hl }"
              :d="e.path"
              :marker-end="e.onPath ? 'url(#gwArrowP)' : 'url(#gwArrow)'"
            />
            <text class="gw-elbl" :class="{ hl: e.hl || e.onPath }" :x="e.labelX" :y="e.labelY" text-anchor="middle">{{ e.label }}</text>
          </g>

          <!-- 拉线临时虚线：从端口拖出时跟随指针 -->
          <path v-if="tempLink.active" class="gw-tmpline" :d="`M${tempLink.x1},${tempLink.y1} L${tempLink.x2},${tempLink.y2}`" />

          <!-- 节点：概念模式为发光圆形节点，实例模式为带类型色条的胶囊卡片节点 -->
          <g
            v-for="n in nodeViews"
            :key="n.id"
            class="gw-node"
            :class="nodeStates[n.id]"
            :data-id="n.id"
            :transform="`translate(${n.x},${n.y})`"
            @pointerdown.stop="onNodePointerDown($event, n)"
          >
            <template v-if="n.shape === 'circle'">
              <circle class="glow" :r="n.r + 9" :fill="n.color" />
              <circle class="ring" :r="n.r + 6" />
              <circle :r="n.r" :fill="n.color" opacity="0.94" stroke="rgba(255,255,255,0.55)" stroke-width="1" />
              <text class="captext" y="4" text-anchor="middle">{{ n.shortLabel }}</text>
            </template>
            <template v-else>
              <rect class="glow" x="-58" y="-19" width="116" height="38" rx="11" :fill="n.color" />
              <rect class="ring" x="-61" y="-22" width="122" height="44" rx="13" />
              <rect class="cap" x="-58" y="-19" width="116" height="38" rx="10" :stroke="n.color" />
              <rect x="-58" y="-19" width="4" height="38" rx="2" :fill="n.color" />
              <text class="captext" x="-49" y="-1">{{ n.shortLabel }}</text>
              <text class="subtext" x="-49" y="12">{{ n.localId }}</text>
            </template>
            <!-- 右侧端口：拖拽到另一节点可基于本体关系创建实例边 -->
            <circle class="gw-port" :cx="n.portX" cy="0" r="5" @pointerdown.stop="onPortPointerDown($event, n)" />
          </g>

          <!-- Shift 框选矩形 -->
          <rect v-if="selBox.active" class="gw-selbox" :x="selBox.x" :y="selBox.y" :width="selBox.w" :height="selBox.h" />
        </svg>

        <!-- HUD：图层、节点数、关系数、视图尺寸 -->
        <div class="gw-hud">
          <span class="gw-chip">{{ mode === 'concept' ? 'Schema 概念层' : '实例数据层' }}</span>
          <span class="gw-chip">节点 <b>{{ nodeViews.length }}</b></span>
          <span class="gw-chip">关系 <b>{{ edgeViews.length }}</b></span>
        </div>

        <!-- 画布工具栏：缩放、全屏、平移、适应、导出、重置、搜索定位 -->
        <div class="gw-toolbar">
          <template v-for="(t, i) in TOOLS" :key="t.name">
            <span v-if="i === 3 || i === 6" class="gw-sep"></span>
            <button class="gw-tbtn" :title="t.title" @click="toolAction(t.name)">
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                <path :d="t.path" />
              </svg>
            </button>
          </template>
        </div>

        <!-- 图例：概念分类或实例类型分组 + 一度关系/路径高亮说明 -->
        <div class="gw-legend">
          <span v-for="l in (mode === 'concept' ? conceptLegend : instanceLegend)" :key="l.label">
            <i :style="{ background: l.color }"></i>{{ l.label }}
          </span>
          <span><i style="background: #9C8CFF"></i>一度关系</span>
          <span><i style="background: #FF6B6B"></i>路径</span>
        </div>

        <!-- 小地图：展示全图节点分布与当前视口，点击可快速定位 -->
        <div ref="miniEl" class="gw-mini" @click="onMiniClick">
          <svg viewBox="0 0 172 108" preserveAspectRatio="none">
            <circle v-for="d in miniMap.dots" :key="d.id" :cx="d.cx" :cy="d.cy" :r="d.r" :fill="d.fill" opacity="0.9" />
            <rect
              :x="viewBox.x * miniMap.s + miniMap.ox"
              :y="viewBox.y * miniMap.s + miniMap.oy"
              :width="viewBox.w * miniMap.s"
              :height="viewBox.h * miniMap.s"
              fill="rgba(139,124,255,0.12)"
              stroke="#9B8CFF"
              stroke-width="1"
            />
          </svg>
        </div>

        <!-- 加载中遮罩 -->
        <div v-if="loading" class="gw-loading">图谱加载中...</div>

        <!-- 空态：无数据时提示重新加载 -->
        <div v-if="!nodeViews.length && !loading" class="gw-empty">
          暂无图谱数据
          <button class="btn btn-sm" style="margin-top: 8px" @click="loadGraph">重新加载</button>
        </div>
      </div>

      <!-- 右侧详情面板：节点/关系详情（属性、关联关系、本体映射与操作按钮） -->
      <div class="card gw-detail-card">
        <!-- 节点详情 -->
        <template v-if="selectedNode">
          <div class="gw-detail-head">
            <h4>{{ selectedNode.label }}</h4>
            <span class="tag" :class="mode === 'concept' ? 'blue' : 'cyan'">{{ mode === 'concept' ? '概念' : '实例' }}</span>
          </div>
          <div class="gw-detail-meta">
            {{ selectedNode.category }} · {{ mode === 'concept' ? '本体概念' : '实例实体' }}
          </div>

          <!-- 概念节点详情：核心属性 / 画布关系 / Schema 关系定义 -->
          <template v-if="mode === 'concept'">
            <div class="mini-title">核心属性</div>
            <template v-if="selectedNodeProps.length">
              <div v-for="p in selectedNodeProps" :key="p.key" class="gw-prop">
                <span>{{ p.label }}</span><b>{{ p.value }}</b>
              </div>
            </template>
            <div v-else class="note" style="margin-top: 0">该概念暂无属性</div>

            <div class="mini-title" style="margin-top: 14px">画布关系 <small>{{ selectedNodeEdges.length }} 条</small></div>
            <template v-if="selectedNodeEdges.length">
              <div v-for="e in selectedNodeEdges" :key="e.id" class="gw-list-row clickable" @click="selectNode(e.otherId)">
                <span>{{ e.label }}</span><b>{{ e.otherLabel }}</b>
              </div>
            </template>
            <div v-else class="note" style="margin-top: 0">暂无连线</div>

            <div class="mini-title" style="margin-top: 14px">Schema 关系定义</div>
            <template v-if="selectedNodeSchemaRelations.length">
              <div v-for="r in selectedNodeSchemaRelations" :key="r.relationKey" class="gw-list-row">
                <span class="mono">{{ r.relationKey }}</span>
                <b>{{ typeName(r.subject) }} → {{ typeName(r.object) }}</b>
              </div>
            </template>
            <div v-else class="note" style="margin-top: 0">该概念暂无绑定关系定义</div>

            <div class="gw-detail-actions">
              <button class="btn btn-sm btn-primary" @click="goOntology">查看本体定义</button>
              <button class="btn btn-sm" @click="centerOn(selectedNode.id)">定位</button>
            </div>
          </template>

          <!-- 实例节点详情：属性信息 / 关联三元组 / 本体映射 三个标签页 -->
          <template v-else>
            <div class="gw-tabbar">
              <button :class="{ on: detailTab === 'attr' }" @click="detailTab = 'attr'">属性信息</button>
              <button :class="{ on: detailTab === 'triple' }" @click="detailTab = 'triple'">关联三元组</button>
              <button :class="{ on: detailTab === 'onto' }" @click="detailTab = 'onto'">本体映射</button>
            </div>

            <!-- 属性信息：展示实例全部非空属性与节点 URI -->
            <template v-if="detailTab === 'attr'">
              <div class="mini-title">实体属性</div>
              <template v-if="selectedNodeProps.length">
                <div v-for="p in selectedNodeProps" :key="p.key" class="gw-kv">
                  <span>{{ p.label }}</span><b>{{ p.value }}</b>
                </div>
              </template>
              <div v-else class="note" style="margin-top: 0">该实例暂无属性</div>
              <div class="gw-kv" style="margin-top: 6px">
                <span>节点 URI</span><b class="mono" style="word-break: break-all">{{ selectedNode.id }}</b>
              </div>
            </template>

            <!-- 关联三元组：点击可跳转到相邻节点 -->
            <template v-else-if="detailTab === 'triple'">
              <div class="mini-title">关联三元组 <small>{{ selectedNodeEdges.length }} 条</small></div>
              <template v-if="selectedNodeEdges.length">
                <div v-for="e in selectedNodeEdges" :key="e.id" class="gw-list-row clickable" @click="selectNode(e.otherId)">
                  <span class="gw-triple">
                    <b>{{ selectedNode.localId }}</b>
                    <em>→ {{ e.label }} →</em>
                    <b>{{ e.otherLocalId || e.otherLabel }}</b>
                  </span>
                </div>
              </template>
              <div v-else class="note" style="margin-top: 0">暂无关联三元组</div>
            </template>

            <!-- 本体映射：实例类型对应的本体对象类型与相关 Schema 关系 -->
            <template v-else>
              <div class="mini-title">本体对象映射</div>
              <div class="gw-kv"><span>对象类型</span><b>{{ selectedNode.typeName }}（{{ selectedNode.type }}）</b></div>
              <div class="gw-kv"><span>类型分组</span><b>{{ selectedNode.category }}</b></div>
              <div class="mini-title" style="margin-top: 12px">相关 Schema 关系</div>
              <template v-if="selectedNodeSchemaRelations.length">
                <div v-for="r in selectedNodeSchemaRelations" :key="r.relationKey" class="gw-list-row">
                  <span class="mono">{{ r.relationKey }}</span>
                  <b>{{ typeName(r.subject) }} → {{ typeName(r.object) }}</b>
                </div>
              </template>
              <div v-else class="note" style="margin-top: 0">该实体类型暂无绑定关系</div>
              <div class="note">画布中的实例边由本体关系实例化产生；从节点右侧端口拖到另一节点即可基于 Schema 建边。</div>
            </template>

            <div class="gw-detail-actions">
              <button class="btn btn-sm btn-primary" @click="setEndpoint('from', selectedNode.id)">设为起点</button>
              <button class="btn btn-sm" @click="setEndpoint('to', selectedNode.id)">设为终点</button>
              <button class="btn btn-sm" :disabled="busy" @click="expandSelected">展开邻居</button>
              <button class="btn btn-sm" @click="centerOn(selectedNode.id)">定位</button>
            </div>
          </template>
        </template>

        <!-- 关系（边）详情：展示本体关系定义与连线端点 -->
        <template v-else-if="selectedEdge && selectedEdgeInfo">
          <div class="gw-detail-head">
            <h4>{{ selectedEdgeInfo.name || '关系详情' }}</h4>
            <span class="tag yellow">关系</span>
          </div>
          <div class="gw-detail-meta">本体关系定义 · 图谱连线</div>

          <div class="mini-title">关系定义</div>
          <div class="gw-kv"><span>关系名称</span><b>{{ selectedEdgeInfo.name || '—' }}</b></div>
          <div class="gw-kv"><span>关系标识</span><b class="mono">{{ selectedEdgeInfo.relationKey || '—' }}</b></div>
          <template v-if="edgeDef">
            <div class="gw-kv">
              <span>定义域</span><b>{{ typeName(edgeDef.subject) }}（{{ edgeDef.subject || '—' }}）</b>
            </div>
            <div class="gw-kv">
              <span>值域</span><b>{{ typeName(edgeDef.object) }}（{{ edgeDef.object || '—' }}）</b>
            </div>
            <div class="gw-kv"><span>基数</span><b>{{ edgeDef.card || '—' }}</b></div>
            <div class="gw-kv">
              <span>可逆</span>
              <b>{{ edgeDef.reversible ? '是' : '否' }}<template v-if="edgeDef.reversible"> · 反向：{{ edgeDef.rev || '—' }}</template></b>
            </div>
            <div class="gw-kv"><span>建模目标</span><b>{{ edgeDef.target || '—' }}</b></div>
            <div class="gw-kv"><span>说明</span><b>{{ edgeDef.desc || '—' }}</b></div>
          </template>
          <div v-else-if="edgeDefError" class="note">{{ edgeDefError }}</div>

          <div class="mini-title" style="margin-top: 12px">连线端点</div>
          <div class="gw-kv"><span>起点</span><b>{{ selectedEdgeInfo.sourceLabel }}</b></div>
          <div class="gw-kv"><span>终点</span><b>{{ selectedEdgeInfo.targetLabel }}</b></div>

          <div class="gw-detail-actions">
            <button v-if="mode === 'instance'" class="btn btn-sm" @click="selectNode(selectedEdge.source)">查看起点</button>
            <button v-if="mode === 'instance'" class="btn btn-sm" @click="selectNode(selectedEdge.target)">查看终点</button>
            <button class="btn btn-sm" @click="clearSelection">取消选中</button>
          </div>
        </template>

        <!-- 空态：未选中节点/关系 -->
        <div v-else class="gw-detail-empty">
          点击图谱中的节点或关系<br />查看属性、关联关系与本体定义
        </div>
      </div>
    </div>

    <!-- 底部三卡：概念模式为关系分布 / 类型分布 / 质量指标；实例模式为路径查询 / 类型分布 / 探索统计 -->
    <div class="gw-bottom">
      <!-- 卡片 1：概念模式展示 Schema 关系分布横向条形图；实例模式展示最短路径查询 -->
      <div class="card">
        <template v-if="mode === 'concept'">
          <div class="card-title">Schema 关系分布</div>
          <div v-if="conceptRelBars.length" class="gw-chart">
            <svg :viewBox="`0 0 360 ${conceptRelBars.length * 32 + 24}`" preserveAspectRatio="xMidYMid meet">
              <g v-for="(d, i) in conceptRelBars" :key="d.name">
                <text x="8" :y="12 + i * 32 + 14" font-size="11" fill="#5A6675">{{ d.name }}</text>
                <rect x="130" :y="12 + i * 32 + 3" :width="d.w" height="16" rx="4" :fill="d.color" />
                <text :x="130 + d.w + 6" :y="12 + i * 32 + 15" font-size="10" fill="#8A94A6">{{ d.value }}</text>
              </g>
            </svg>
          </div>
          <div v-else class="empty" style="padding: 20px 8px">暂无关系数据</div>
        </template>
        <template v-else>
          <div class="card-title">路径查询 <span class="sub">两实体间最短关系链路</span></div>
          <div class="gw-path-form">
            <select v-model="pathFrom" class="gw-path-sel">
              <option value="">选择起点</option>
              <option v-for="n in nodeViews" :key="n.id" :value="n.id">{{ n.label }}（{{ n.localId }}）</option>
            </select>
            <span class="gw-path-arrow">→</span>
            <select v-model="pathTo" class="gw-path-sel">
              <option value="">选择终点</option>
              <option v-for="n in nodeViews" :key="n.id" :value="n.id">{{ n.label }}（{{ n.localId }}）</option>
            </select>
            <button class="btn btn-primary btn-sm" :disabled="!pathFrom || !pathTo || busy" @click="queryPath">查询</button>
            <button class="btn btn-sm" @click="clearPath">清除</button>
          </div>
          <div class="gw-pathbox" :class="{ fail: pathResult && !pathResult.found }">
            <template v-if="!pathResult">选择起点与终点，点击「查询」查看两者之间的关系链路，并在图谱中高亮。</template>
            <template v-else-if="pathResult.found">
              <b>最短路径 · {{ pathResult.edges?.length ?? 0 }} 跳</b><br />
              <template v-for="(n, i) in pathResult.nodes" :key="n.id">
                <template v-if="i > 0"> → {{ pathEdgeLabel(i - 1) }} → </template><b>{{ n.label }}</b>
              </template>
            </template>
            <template v-else>{{ pathResult.message || '未找到两者之间的可达路径，请更换起止节点。' }}</template>
          </div>
        </template>
      </div>

      <!-- 卡片 2：类型分布环形图（概念分类 / 实例类型分组） -->
      <div class="card">
        <div class="card-title">{{ mode === 'concept' ? '概念类型分布' : '实例实体类型分布' }}</div>
        <div v-if="activeDonut.items.length" class="gw-chart">
          <svg :viewBox="`0 0 360 ${activeDonut.h}`" preserveAspectRatio="xMidYMid meet">
            <template v-if="activeDonut.single">
              <circle cx="100" cy="100" r="55" fill="none" :stroke="activeDonut.items[0].color" stroke-width="26" />
            </template>
            <template v-else>
              <path v-for="(a, i) in activeDonut.arcs" :key="i" :d="a.d" :fill="a.color" />
            </template>
            <text x="100" y="98" text-anchor="middle" font-size="20" font-weight="700" fill="#1F2733">{{ activeDonut.total }}</text>
            <text x="100" y="116" text-anchor="middle" font-size="10" fill="#8A94A6">总量</text>
            <g v-for="(it, i) in activeDonut.items" :key="it.name">
              <rect x="208" :y="38 + i * 24" width="10" height="10" rx="2" :fill="it.color" />
              <text x="225" :y="38 + i * 24 + 10" font-size="11" fill="#5A6675">{{ it.name }} {{ it.value }}</text>
            </g>
          </svg>
        </div>
        <div v-else class="empty" style="padding: 20px 8px">暂无数据</div>
      </div>

      <!-- 卡片 3：概念模式展示图谱质量指标；实例模式展示探索统计 -->
      <div class="card">
        <template v-if="mode === 'concept'">
          <div class="card-title">图谱质量指标</div>
          <div class="gw-prop"><span>三元组总数</span><b>{{ formatNum(conceptMetrics.triples) }}</b></div>
          <div class="gw-prop"><span>概念节点</span><b>{{ conceptMetrics.nodes }}</b></div>
          <div class="gw-prop"><span>关系定义</span><b>{{ conceptMetrics.edges }}</b></div>
          <div class="gw-prop"><span>孤立节点</span><b>{{ conceptMetrics.isolated }}</b></div>
          <div class="gw-prop"><span>已发布对象</span><b>{{ conceptMetrics.published }} / {{ conceptMetrics.total }}</b></div>
          <button class="btn btn-sm" style="margin-top: 12px" @click="router.push('/quality')">前往质量中心 →</button>
        </template>
        <template v-else>
          <div class="card-title">探索统计</div>
          <div class="gw-prop"><span>实例实体</span><b>{{ instanceStats.totalNodes }}</b></div>
          <div class="gw-prop"><span>实例关系</span><b>{{ instanceStats.totalEdges }}</b></div>
          <div class="gw-prop"><span>当前可见</span><b>{{ instanceStats.visible }} / {{ nodeViews.length }} 个</b></div>
          <div class="gw-prop"><span>图谱三元组</span><b>{{ formatNum(instanceStats.triples) }}</b></div>
          <div class="note">点节点看属性；从端口拖线可基于本体关系新建实例边；选择起点与终点可查询最短路径。</div>
        </template>
      </div>
    </div>

    <!-- 新增节点弹窗：选择对象类型、填写节点标识/名称/状态与扩展属性 JSON -->
    <Modal v-model="nodeModal" title="新增实例节点" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>对象类型 *</label>
          <select v-model="nodeForm.type">
            <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
          </select>
        </div>
        <div class="field">
          <label>节点标识（唯一）*</label>
          <input v-model="nodeForm.id" class="txt" placeholder="如 PV-DEMO-01" />
        </div>
        <div class="field">
          <label>节点名称 / 标签 *</label>
          <input v-model="nodeForm.label" class="txt" placeholder="如 演示光伏站点" />
        </div>
        <div class="field">
          <label>状态</label>
          <input v-model="nodeForm.status" class="txt" placeholder="运行 / 在线 / 告警" />
        </div>
        <div class="field full">
          <label>扩展属性（JSON 对象，可选）</label>
          <textarea
            v-model="nodeForm.propsText"
            class="txt mono"
            rows="4"
            placeholder='{"code":"PV-DEMO-01","energyType":"光伏","capacityKw":"120"}'
          ></textarea>
          <span class="hint">属性将写入 urn:ontology:attr:{key} 谓词；与上方字段合并，name 取节点名称。</span>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="nodeModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitNode">{{ busy ? '写入中...' : '确认写入' }}</button>
      </template>
    </Modal>

    <!-- 新增关系弹窗：选择起点/终点节点与关系定义，展示所选关系的定义域/值域约束提示 -->
    <Modal v-model="edgeModal" title="新增实例关系" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>起点节点 *</label>
          <select v-model="edgeForm.source">
            <option value="">请选择</option>
            <option v-for="n in nodeViews" :key="n.id" :value="n.id">{{ n.label }}（{{ n.typeName || n.type }}）</option>
          </select>
        </div>
        <div class="field">
          <label>终点节点 *</label>
          <select v-model="edgeForm.target">
            <option value="">请选择</option>
            <option v-for="n in nodeViews" :key="n.id" :value="n.id">{{ n.label }}（{{ n.typeName || n.type }}）</option>
          </select>
        </div>
        <div class="field full">
          <label>关系定义 *</label>
          <select v-model="edgeForm.relationKey">
            <option value="">请选择关系</option>
            <option v-for="r in relations" :key="r.relationKey" :value="r.relationKey">
              {{ r.name }}（{{ r.relationKey }}）：{{ typeName(r.subject) }} → {{ typeName(r.object) }}
            </option>
          </select>
          <span v-if="selectedRelation" class="hint">
            约束：起点须为「{{ typeName(selectedRelation.subject) }}」或其子类型，终点须为「{{ typeName(selectedRelation.object) }}」或其子类型；基数 {{ selectedRelation.card }}。
          </span>
        </div>
      </div>
      <div class="note">同一主语同一关系谓词重复写入时，后端会先删除旧三元组再插入，保证关系写入幂等。</div>
      <template #footer>
        <button class="btn" @click="edgeModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitEdge">{{ busy ? '写入中...' : '确认写入' }}</button>
      </template>
    </Modal>

    <!-- SPARQL 只读查询弹窗：输入查询语句、恢复示例、执行查询并展示结果表格 -->
    <Modal v-model="sparqlModal" title="SPARQL 只读查询" width="xwide">
      <textarea v-model="sparqlText" class="txt mono" rows="7" spellcheck="false"></textarea>
      <div class="row mt8">
        <button class="btn btn-sm btn-primary" :disabled="busy" @click="runSparql">{{ busy ? '查询中...' : '执行查询' }}</button>
        <button class="btn btn-sm" @click="resetSparql">恢复示例</button>
        <span class="muted fs12">仅允许 SELECT / ASK / CONSTRUCT / DESCRIBE，写操作会被后端 41004 拒绝</span>
      </div>
      <div v-if="sparqlResult" class="mt12">
        <div class="mini-title">结果 {{ sparqlResult.count }} 行</div>
        <div v-if="sparqlRows.length" class="table-wrap" style="max-height: 320px; overflow: auto; border: 1px solid var(--line); border-radius: 8px">
          <table>
            <thead>
              <tr>
                <th v-for="col in sparqlCols" :key="col">{{ col }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(row, i) in sparqlRows" :key="i">
                <td v-for="col in sparqlCols" :key="col" class="mono fs12" style="word-break: break-all">{{ row[col] }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="empty">查询成功，无返回行</div>
      </div>
    </Modal>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'

const router = useRouter()
const route = useRoute()

/* ============ 画布 DOM 引用与基础状态 ============ */
// 画布外层容器（全屏目标）与 SVG 元素引用
const wrapEl = ref<HTMLElement | null>(null)
const svgEl = ref<SVGSVGElement | null>(null)
// 小地图容器引用（点击定位视口）
const miniEl = ref<HTMLElement | null>(null)
// 筛选栏搜索输入框引用（工具栏搜索按钮聚焦用）
const searchInputEl = ref<HTMLInputElement | null>(null)

// 当前视图模式：concept 概念图谱 / instance 实例探索
const mode = ref<'concept' | 'instance'>(route.query.mode === 'instance' ? 'instance' : 'concept')
// 图谱数据加载中标记、写操作/路径查询进行中标记
const loading = ref(false)
const busy = ref(false)
// 画布平移中标记（控制抓取光标）
const panning = ref(false)
// 当前租户标识（从 localStorage 读取）
const tenant = ref(localStorage.getItem('ontology_tenant') || 'default')
const tenantLabel = computed(() => tenant.value)

/* ============ 后端元数据与图谱数据 ============ */
// 本体对象类型、对象关系定义与三元组统计
const objects = ref<any[]>([])
const relations = ref<any[]>([])
const stats = ref<any>({ triples: 0 })
// 实例图谱后端返回的过滤前总数（用于底部探索统计）
const graphTotals = ref({ nodes: 0, edges: 0 })
// 当前画布中的原始节点与边（来自 /api/graph/concept 或 /api/graph/instances，以及展开/路径合并结果）
const rawNodes = ref<any[]>([])
const rawEdges = ref<any[]>([])
// 节点布局坐标表：id -> { x, y }，拖拽节点时直接修改对应坐标
const positions = ref<Record<string, { x: number; y: number }>>({})

/* ============ 视口（SVG viewBox） ============ */
// viewBox 决定画布的平移与缩放：x/y 为左上角世界坐标，w/h 为可视宽高
const viewBox = reactive({ x: 0, y: 0, w: 1200, h: 760 })
// 模板绑定用字符串（取整避免小数抖动）
const viewBoxStr = computed(
  () => `${Math.round(viewBox.x)} ${Math.round(viewBox.y)} ${Math.round(viewBox.w)} ${Math.round(viewBox.h)}`
)

/* ============ 选中态与高亮 ============ */
// 当前选中的节点 id（与 selectedEdge 互斥）
const selectedNodeId = ref('')
// 当前选中的边（原始边对象）
const selectedEdge = ref<any>(null)
// 选中边对应的本体关系定义（来自 /api/graph/edge-definition）
const edgeDef = ref<any>(null)
// 关系定义查询失败时的提示文案
const edgeDefError = ref('')
// 实例详情标签页：attr 属性信息 / triple 关联三元组 / onto 本体映射
const detailTab = ref<'attr' | 'triple' | 'onto'>('attr')
// 多选/高亮节点集合（框选、定位匹配、展开一度邻居）
const multiSet = ref<Set<string>>(new Set())

/* ============ 筛选与查询条件 ============ */
// 搜索关键词（名称、本地标识、属性值模糊匹配）
const searchText = ref('')
// 概念模式分类过滤（all 或概念分类名）
const kindFilter = ref('all')
// 实例模式对象类型过滤（空串表示全部，变化时重新请求后端）
const typeFilter = ref('')
// 实例模式能源形态过滤（all 或 光伏/储能/油机/换电/充电/备电）
const energyFilter = ref('all')
// 实例模式展开层级：1 一度 / 2 二度 / 9 全部（仅影响选中节点周围的弱化范围）
const depthFilter = ref('2')
// 能源形态枚举（与后端演示数据 props.energyType 对齐）
const ENERGY_FORMS = ['光伏', '储能', '油机', '换电', '充电', '备电']

/* ============ 路径查询状态 ============ */
// 路径起点/终点节点 id 与查询结果
const pathFrom = ref('')
const pathTo = ref('')
const pathResult = ref<any>(null)

/* ============ 指针拖拽状态 ============ */
// 拖拽状态机：node 拖节点 / pan 平移画布 / link 端口拉线 / box Shift 框选
interface DragState {
  type: 'node' | 'pan' | 'link' | 'box'
  id?: string
  sx?: number
  sy?: number
  ox?: number
  oy?: number
  cx?: number
  cy?: number
  vx?: number
  vy?: number
  moved?: boolean
}
let dragState: DragState | null = null
// 端口拉线的临时虚线（跟随指针）
const tempLink = reactive({ active: false, x1: 0, y1: 0, x2: 0, y2: 0 })
// Shift 框选矩形
const selBox = reactive({ active: false, x: 0, y: 0, w: 0, h: 0 })

/* ============ 弹窗状态 ============ */
// 新增节点弹窗与表单
const nodeModal = ref(false)
const nodeForm = reactive({ type: '', id: '', label: '', status: '运行', propsText: '' })
// 新增关系弹窗与表单；selectedRelation 为当前所选关系定义（展示约束提示）
const edgeModal = ref(false)
const edgeForm = reactive({ source: '', target: '', relationKey: '' })
const selectedRelation = computed(() => relations.value.find((r) => r.relationKey === edgeForm.relationKey))
// SPARQL 弹窗、查询文本、结果行与表格列
const sparqlModal = ref(false)
const sparqlText = ref('')
const sparqlResult = ref<any>(null)
const sparqlRows = ref<any[]>([])
const sparqlCols = ref<string[]>([])

/* ============ 颜色与图标常量 ============ */
// 通用调色盘（图表、未知分类兜底）
const PALETTE = ['#7C5CFC', '#2E7CF6', '#22A06B', '#F2A93B', '#0EA5A5', '#E5484D', '#8B5CF6', '#B87516']
// 概念分类配色：沿用原型「紫色核心 / 蓝色特化 / 绿色事件 / 橙色组织」的语义
const CONCEPT_CATEGORY_COLORS: Record<string, string> = {
  物理对象: '#7C5CFC',
  特化对象: '#2E7CF6',
  业务对象: '#6366F1',
  组织对象: '#F2A93B',
  运营事件: '#22A06B',
  配置对象: '#0EA5A5',
  其他: '#8A94A6',
}
// 实例类型分组：把细分的对象类型归并为原型图例中的 7 类 + 其他
const INSTANCE_GROUPS = [
  { key: 'project', label: '项目/客户', color: '#7C5CFC', types: ['Project', 'Customer', 'Organization'] },
  { key: 'site', label: '点位', color: '#2E7CF6', types: ['Site'] },
  {
    key: 'device',
    label: '设备',
    color: '#0EA5A5',
    types: ['Device', 'MultiEnergyDevice', 'PvStation', 'StorageCabinet', 'DieselGen', 'SwapCabinet', 'ChargePile', 'BackupPower'],
  },
  { key: 'alarm', label: '告警', color: '#E5484D', types: ['Alarm'] },
  { key: 'workorder', label: '工单', color: '#22A06B', types: ['WorkOrder'] },
  { key: 'inspect', label: '巡检/维保', color: '#F2A93B', types: ['Inspection', 'Maintenance'] },
  { key: 'price', label: '电价/结算', color: '#8A94A6', types: ['PricePlan', 'Settlement'] },
  { key: 'other', label: '其他', color: '#6366F1', types: [] },
]
// 属性 key 到中文名称的映射（详情面板展示用，未命中时回退原始 key）
const PROP_LABELS: Record<string, string> = {
  code: '编码',
  name: '名称',
  parent: '上级/父类',
  status: '状态',
  source: '来源',
  description: '说明',
  energyType: '能源形态',
  capacityKw: '容量(kW)',
  capacityKwh: '容量(kWh)',
  soc: '荷电状态(%)',
  online: '在线状态',
  pointNo: '点号映射',
  model: '型号',
  vendor: '厂商',
  alarmId: '告警编号',
  severity: '严重级别',
  type: '类型',
  occurTime: '发生时间',
  deviceCode: '关联设备',
  woId: '工单编号',
  assignee: '处理人',
  priority: '优先级',
  businessType: '业务类型',
  area: '所属区域',
  industry: '行业',
  month: '生效月份',
  siteId: '关联点位',
  valley: '谷段',
  peak: '峰段',
  slotCount: '仓位数',
  powerKw: '功率(kW)',
  tenant: '租户',
  scope: '授权范围',
}
// 画布工具栏按钮：图标路径与提示文案（顺序与原型一致，第 3、6 项前加分隔线）
const TOOLS = [
  { name: 'zoomout', title: '缩小', path: 'M5 12h14' },
  { name: 'zoomin', title: '放大', path: 'M12 5v14M5 12h14' },
  { name: 'full', title: '全屏', path: 'M4 9V4h5M20 9V4h-5M4 15v5h5M20 15v5h-5' },
  { name: 'left', title: '左移', path: 'M15 18l-6-6 6-6' },
  { name: 'right', title: '右移', path: 'M9 18l6-6-6-6' },
  { name: 'fit', title: '适应画布', path: 'M3 12a9 9 0 1 0 3-6.7M3 4v5h5' },
  { name: 'export', title: '导出 SVG', path: 'M12 3v12M7 10l5 5 5-5M4 20h16' },
  { name: 'reset', title: '重置', path: 'M4 4v6h6M20 20v-6h-6M4.5 15a8 8 0 0 0 13.4 3M19.5 9A8 8 0 0 0 6 6' },
  { name: 'search', title: '搜索定位', path: 'M11 4a7 7 0 1 1 0 14 7 7 0 0 1 0-14zM20 20l-4-4' },
]

/* ============ 基础工具函数 ============ */
// 根据对象类型编码解析中文名称，未找到时回退为原始编码
function typeName(code: string) {
  if (!code) return '—'
  const found = objects.value.find((o) => o.code === code)
  return found ? found.cn : code
}
// 数字千分位格式化，非法值回退为 0
function formatNum(v: any) {
  const n = Number(v || 0)
  return Number.isNaN(n) ? '0' : n.toLocaleString('zh-CN')
}
// 属性 key 转中文标签
function propLabel(key: string) {
  return PROP_LABELS[key] || key
}
// 实例对象类型编码 → 所属分组（未定义的类型归入「其他」）
function instanceGroup(type: string) {
  return INSTANCE_GROUPS.find((g) => g.types.includes(type)) || INSTANCE_GROUPS[INSTANCE_GROUPS.length - 1]
}
// 概念节点分类推导：父级是已定义对象编码时归为「特化对象」，否则直接使用父级分类名
function conceptCategoryOf(node: any, codeSet: Set<string>) {
  const parent = String(node?.props?.parent || '').trim()
  if (!parent) return '其他'
  return codeSet.has(parent) ? '特化对象' : parent
}

/* ============ 节点/边派生数据 ============ */
// 节点度数表：统计每个节点相连的边数（用于概念节点半径与孤立节点指标）
const degreeMap = computed(() => {
  const map: Record<string, number> = {}
  const ids = new Set(rawNodes.value.map((n: any) => n.id))
  rawEdges.value.forEach((e: any) => {
    if (ids.has(e.source)) map[e.source] = (map[e.source] || 0) + 1
    if (ids.has(e.target)) map[e.target] = (map[e.target] || 0) + 1
  })
  return map
})

// 概念分类汇总表：分类名 -> { color, count }，按节点出现顺序分配兜底颜色
const conceptCategoryMap = computed(() => {
  const map: Record<string, { color: string; count: number }> = {}
  const codeSet = new Set(rawNodes.value.map((n: any) => String(n.localId || '')))
  let extra = 0
  rawNodes.value.forEach((n: any) => {
    const cat = conceptCategoryOf(n, codeSet)
    if (!map[cat]) {
      map[cat] = { color: CONCEPT_CATEGORY_COLORS[cat] || PALETTE[(extra++ + 4) % PALETTE.length], count: 0 }
    }
    map[cat].count++
  })
  return map
})

// 节点视图列表：把后端原始节点加工成画布渲染需要的几何与样式信息
const nodeViews = computed(() => {
  const codeSet = new Set(rawNodes.value.map((n: any) => String(n.localId || '')))
  const isConcept = mode.value === 'concept'
  return rawNodes.value.map((n: any) => {
    const pos = positions.value[n.id] || { x: 0, y: 0 }
    const type = String(n.type || 'Unknown')
    const typeNameStr = String(n.typeName || typeName(type))
    const props = n.props && typeof n.props === 'object' ? n.props : {}
    // 分类与配色：概念模式按分类着色，实例模式按类型分组着色
    const category = isConcept ? conceptCategoryOf(n, codeSet) : instanceGroup(type).label
    const color = isConcept ? conceptCategoryMap.value[category]?.color || '#7C5CFC' : instanceGroup(type).color
    // 概念节点为圆形，半径随度数增大（基础 25 保证 4 个汉字 12px 可完整显示）；实例节点为固定尺寸胶囊
    const degree = degreeMap.value[n.id] || 0
    const r = isConcept ? Math.min(34, 25 + Math.round(Math.sqrt(degree) * 3)) : 16
    const label = String(n.label || n.localId || n.id)
    return {
      id: String(n.id),
      raw: n,
      label,
      localId: String(n.localId || ''),
      type,
      typeName: typeNameStr,
      category,
      color,
      shape: isConcept ? ('circle' as const) : ('pill' as const),
      r,
      x: pos.x,
      y: pos.y,
      // 节点内短标签：概念圆形最多 5 字，实例胶囊最多 8 字并加省略号（避免超出 116px 胶囊宽度）
      shortLabel: isConcept ? (label.length > 5 ? label.slice(0, 5) : label) : label.length > 8 ? label.slice(0, 8) + '…' : label,
      props,
      energyType: String(props.energyType || ''),
      degree,
      // 右侧端口横坐标：圆形节点在圆外侧，胶囊节点在卡片右边缘
      portX: isConcept ? r + 8 : 64,
    }
  })
})

// 节点 id -> 节点视图 的映射，供边几何计算与详情面板查找
const nodeMap = computed(() => new Map(nodeViews.value.map((n) => [n.id, n])))

// 满足筛选条件的节点集合（搜索关键词、概念分类、实例能源形态）
const matchedIds = computed(() => {
  const q = searchText.value.trim().toLowerCase()
  const set = new Set<string>()
  nodeViews.value.forEach((n) => {
    let ok = true
    // 1. 关键词匹配：名称、本地标识或任意属性值包含关键词
    if (q) {
      const inLabel = n.label.toLowerCase().includes(q) || n.localId.toLowerCase().includes(q)
      const inProps = Object.values(n.props).some((v: any) => String(v ?? '').toLowerCase().includes(q))
      ok = inLabel || inProps
    }
    // 2. 概念模式分类过滤
    if (ok && mode.value === 'concept' && kindFilter.value !== 'all' && n.category !== kindFilter.value) ok = false
    // 3. 实例模式能源形态过滤：没有 energyType 属性的节点不参与该过滤
    if (ok && mode.value === 'instance' && energyFilter.value !== 'all' && n.energyType && n.energyType !== energyFilter.value) ok = false
    if (ok) set.add(n.id)
  })
  return set
})

// 以选中节点为起点的 BFS 距离表（仅实例模式使用，用于「展开层级」弱化）
const distMap = computed(() => {
  const dist: Record<string, number> = {}
  const start = selectedNodeId.value
  if (!start || mode.value !== 'instance') return dist
  const adj: Record<string, string[]> = {}
  rawEdges.value.forEach((e: any) => {
    if (!adj[e.source]) adj[e.source] = []
    if (!adj[e.target]) adj[e.target] = []
    adj[e.source].push(e.target)
    adj[e.target].push(e.source)
  })
  dist[start] = 0
  let frontier: string[] = [start]
  // 逐层向外扩展，最多 9 层
  for (let d = 1; d <= 9; d++) {
    const next: string[] = []
    frontier.forEach((cur) => {
      ;(adj[cur] || []).forEach((nb) => {
        if (dist[nb] === undefined) {
          dist[nb] = d
          next.push(nb)
        }
      })
    })
    if (!next.length) break
    frontier = next
  }
  return dist
})

// 选中节点的一度邻居集合
const neighborSet = computed(() => {
  const set = new Set<string>()
  const sel = selectedNodeId.value
  if (!sel) return set
  rawEdges.value.forEach((e: any) => {
    if (e.source === sel) set.add(e.target)
    if (e.target === sel) set.add(e.source)
  })
  return set
})

// 路径查询结果中的节点 id 集合
const pathNodeIds = computed(() => {
  const set = new Set<string>()
  if (pathResult.value?.found) (pathResult.value.nodes || []).forEach((n: any) => set.add(String(n.id)))
  return set
})
// 路径查询结果中的边 id 集合与无向端点对集合（用于兼容反向边）
const pathEdgeIds = computed(() => {
  const set = new Set<string>()
  if (pathResult.value?.found) (pathResult.value.edges || []).forEach((e: any) => set.add(String(e.id)))
  return set
})
const pathEdgePairs = computed(() => {
  const set = new Set<string>()
  if (pathResult.value?.found) {
    ;(pathResult.value.edges || []).forEach((e: any) => {
      const s = String(e.source)
      const t = String(e.target)
      set.add(s < t ? `${s}>${t}` : `${t}>${s}`)
    })
  }
  return set
})

// 节点状态类名表：dim 弱化 / onpath 路径 / sel 选中 / near 邻居 / 空串 默认
const nodeStates = computed(() => {
  const map: Record<string, string> = {}
  const depth = mode.value === 'instance' ? parseInt(depthFilter.value, 10) || 9 : 9
  const sel = selectedNodeId.value
  const dist = distMap.value
  const matched = matchedIds.value
  const multi = multiSet.value
  const pathNodes = pathNodeIds.value
  const neighbors = neighborSet.value
  nodeViews.value.forEach((n) => {
    // 1. 不满足筛选条件，或实例模式下超出展开层级 → 弱化
    let dim = !matched.has(n.id)
    if (!dim && sel && dist[n.id] !== undefined && dist[n.id] > depth) dim = true
    if (dim) {
      map[n.id] = 'dim'
      return
    }
    // 2. 高亮优先级：路径节点 > 选中节点 > 多选/一度邻居
    if (pathNodes.has(n.id)) map[n.id] = 'onpath'
    else if (n.id === sel) map[n.id] = 'sel'
    else if (multi.has(n.id) || (sel && neighbors.has(n.id))) map[n.id] = 'near'
    else map[n.id] = ''
  })
  return map
})

// 边视图列表：计算弧线路径、标签位置与高亮状态
const edgeViews = computed(() => {
  const map = nodeMap.value
  const sel = selectedNodeId.value
  const pathEdges = pathEdgeIds.value
  const pathPairs = pathEdgePairs.value
  const out: any[] = []
  rawEdges.value.forEach((e: any) => {
    const a = map.get(e.source)
    const b = map.get(e.target)
    // 两端节点不在当前画布中时跳过，避免悬空边
    if (!a || !b) return
    const dx = b.x - a.x
    const dy = b.y - a.y
    const d = Math.hypot(dx, dy) || 1
    // 1. 起止点按节点外形半径内缩，避免连线穿过节点
    const ra = Math.min(a.shape === 'circle' ? a.r + 5 : 62, d / 2)
    const rb = Math.min(b.shape === 'circle' ? b.r + 5 : 62, d / 2)
    const x1 = a.x + (dx / d) * ra
    const y1 = a.y + (dy / d) * ra
    const x2 = b.x - (dx / d) * rb
    const y2 = b.y - (dy / d) * rb
    // 2. 二次贝塞尔弧线：控制点沿法线偏移，形成轻微弯曲
    const mx = (x1 + x2) / 2
    const my = (y1 + y2) / 2
    const off = Math.min(52, Math.hypot(x2 - x1, y2 - y1) * 0.16)
    const cx = mx - (dy / d) * off
    const cy = my + (dx / d) * off
    // 3. 标签放在弧线中点上方，保证压在弧线上且带描边可读
    const lx = (x1 + 2 * cx + x2) / 4
    const ly = (y1 + 2 * cy + y2) / 4 - 6
    const pairKey = e.source < e.target ? `${e.source}>${e.target}` : `${e.target}>${e.source}`
    const onPath = pathEdges.has(String(e.id)) || pathPairs.has(pairKey)
    const hl = !!sel && (e.source === sel || e.target === sel) && !onPath
    out.push({
      id: String(e.id),
      raw: e,
      sourceId: String(e.source),
      targetId: String(e.target),
      label: String(e.label || e.relationKey || '关联'),
      relationKey: String(e.relationKey || ''),
      path: `M${x1},${y1} Q${cx},${cy} ${x2},${y2}`,
      labelX: lx,
      labelY: ly,
      onPath,
      hl,
    })
  })
  return out
})

/* ============ 详情面板派生数据 ============ */
// 当前选中的节点视图
const selectedNode = computed(() => nodeViews.value.find((n) => n.id === selectedNodeId.value) || null)

// 选中节点在画布上的关联边列表（含对端节点信息，点击可跳转）
const selectedNodeEdges = computed(() => {
  const id = selectedNodeId.value
  if (!id) return []
  return rawEdges.value
    .filter((e: any) => e.source === id || e.target === id)
    .map((e: any) => {
      const out = e.source === id
      const otherId = out ? e.target : e.source
      const other = nodeMap.value.get(otherId)
      return {
        id: String(e.id),
        label: String(e.label || e.relationKey || '关联'),
        direction: out ? 'out' : 'in',
        otherId,
        otherLabel: other?.label || otherId,
        otherLocalId: other?.localId || '',
      }
    })
})

// 选中节点对应的本体关系定义列表（概念节点按 localId 匹配 subject/object）
const selectedNodeSchemaRelations = computed(() => {
  const code = selectedNode.value?.localId
  if (!code) return []
  return relations.value.filter((r: any) => r.subject === code || r.object === code)
})

// 选中节点的非空属性列表（转中文标签）
const selectedNodeProps = computed(() => {
  const props = selectedNode.value?.props || {}
  return Object.entries(props)
    .filter(([, v]) => v !== null && v !== undefined && String(v).trim() !== '')
    .map(([k, v]) => ({ key: k, label: propLabel(k), value: String(v) }))
})

// 选中边的展示信息（关系名称/标识与起终点节点）
const selectedEdgeInfo = computed(() => {
  const e = selectedEdge.value
  if (!e) return null
  const src = nodeMap.value.get(e.source)
  const tgt = nodeMap.value.get(e.target)
  return {
    name: edgeDef.value?.name || e.label || e.relationKey || '',
    relationKey: e.relationKey || edgeDef.value?.relationKey || '',
    sourceLabel: src ? `${src.label}（${src.localId || src.type}）` : String(e.source),
    targetLabel: tgt ? `${tgt.label}（${tgt.localId || tgt.type}）` : String(e.target),
  }
})

/* ============ 图例、图表与指标派生数据 ============ */
// 概念分类图例（按出现顺序）
const conceptLegend = computed(() =>
  Object.keys(conceptCategoryMap.value).map((name) => ({ label: name, color: conceptCategoryMap.value[name].color }))
)

// 概念模式：Schema 关系分布横向条形图数据（按关系名称计数，取前 7）
const conceptRelBars = computed(() => {
  if (mode.value !== 'concept') return []
  const counts: Record<string, number> = {}
  rawEdges.value.forEach((e: any) => {
    const name = String(e.label || e.relationKey || '关联')
    counts[name] = (counts[name] || 0) + 1
  })
  const rows = Object.entries(counts)
    .map(([name, value]) => ({ name, value }))
    .sort((a, b) => b.value - a.value)
    .slice(0, 7)
  const max = Math.max(...rows.map((r) => r.value), 1)
  return rows.map((r, i) => ({ ...r, w: Math.max(8, (r.value / max) * 170), color: PALETTE[i % PALETTE.length] }))
})

// 环形图几何计算：输入 [{ name, value, color }]，返回扇环路径、总量与画布高度
function buildDonut(items: { name: string; value: number; color: string }[]) {
  const total = items.reduce((s, it) => s + it.value, 0) || 1
  // 图例逐行排列，条目多时同步增高 viewBox
  const h = Math.max(200, 46 + items.length * 24)
  const cx = 100
  const cy = 100
  const r = 68
  const ir = 42
  let a0 = -Math.PI / 2
  const arcs = items.map((it) => {
    const a1 = a0 + (2 * Math.PI * it.value) / total
    const large = a1 - a0 > Math.PI ? 1 : 0
    const pt = (rad: number, ang: number) => `${(cx + rad * Math.cos(ang)).toFixed(2)},${(cy + rad * Math.sin(ang)).toFixed(2)}`
    const d = `M ${pt(r, a0)} A ${r},${r} 0 ${large} 1 ${pt(r, a1)} L ${pt(ir, a1)} A ${ir},${ir} 0 ${large} 0 ${pt(ir, a0)} Z`
    a0 = a1
    return { d, color: it.color }
  })
  return { items, arcs, total, h, single: items.length === 1 }
}

// 概念类型分布环形图数据（按概念分类）
const conceptKindDonut = computed(() => {
  const map = conceptCategoryMap.value
  const items = Object.keys(map)
    .map((name) => ({ name, value: map[name].count, color: map[name].color }))
    .sort((a, b) => b.value - a.value)
  return buildDonut(items)
})

// 实例实体类型分布环形图数据（按类型分组）
const instanceTypeDonut = computed(() => {
  const counts: Record<string, number> = {}
  rawNodes.value.forEach((n: any) => {
    const g = instanceGroup(String(n.type || 'Unknown'))
    counts[g.key] = (counts[g.key] || 0) + 1
  })
  const items = INSTANCE_GROUPS.filter((g) => counts[g.key]).map((g) => ({
    name: g.label,
    value: counts[g.key],
    color: g.color,
  }))
  return buildDonut(items)
})

// 当前模式展示的环形图数据
const activeDonut = computed(() => (mode.value === 'concept' ? conceptKindDonut.value : instanceTypeDonut.value))

// 实例类型图例（只展示当前画布中出现的分组）
const instanceLegend = computed(() => instanceTypeDonut.value.items.map((it) => ({ label: it.name, color: it.color })))

// 概念模式质量指标
const conceptMetrics = computed(() => {
  const nodes = rawNodes.value
  const published = nodes.filter((n: any) => String(n.props?.status || '') === '已发布').length
  const isolated = nodes.filter((n: any) => !(degreeMap.value[n.id] || 0)).length
  return {
    triples: stats.value?.triples || 0,
    nodes: nodes.length,
    edges: rawEdges.value.length,
    isolated,
    published,
    total: nodes.length,
  }
})

// 实例模式探索统计
const instanceStats = computed(() => ({
  totalNodes: graphTotals.value.nodes || rawNodes.value.length,
  totalEdges: graphTotals.value.edges || rawEdges.value.length,
  visible: nodeViews.value.filter((n) => matchedIds.value.has(n.id)).length,
  triples: stats.value?.triples || 0,
}))

// 小地图几何：把全部节点等比缩放进 172×108 的小视口，并记录当前视口矩形
const miniMap = computed(() => {
  const list = nodeViews.value
  if (!list.length) return { s: 1, ox: 0, oy: 0, dots: [] as any[] }
  let minX = Infinity
  let maxX = -Infinity
  let minY = Infinity
  let maxY = -Infinity
  list.forEach((n) => {
    minX = Math.min(minX, n.x)
    maxX = Math.max(maxX, n.x)
    minY = Math.min(minY, n.y)
    maxY = Math.max(maxY, n.y)
  })
  const s = Math.min(172 / (maxX - minX + 60), 108 / (maxY - minY + 60))
  const ox = (172 - (maxX - minX) * s) / 2 - minX * s
  const oy = (108 - (maxY - minY) * s) / 2 - minY * s
  const dots = list.map((n) => ({
    id: n.id,
    cx: Number((n.x * s + ox).toFixed(1)),
    cy: Number((n.y * s + oy).toFixed(1)),
    r: n.shape === 'circle' ? 2.8 : 2,
    fill: n.color,
  }))
  return { s, ox, oy, dots }
})

/* ============ 自动布局算法 ============ */
// 概念图谱力导向布局（Fruchterman-Reingold 简化版 + 碰撞消解，固定迭代次数保证结果确定）
function computeConceptLayout(list: any[], edgeList: any[]) {
  const n = list.length
  const pos: Record<string, { x: number; y: number }> = {}
  if (!n) return pos
  // 1. 初始位置：按节点顺序均匀分布在椭圆上，并用索引扰动半径，避免完全对称导致斥力方向退化
  list.forEach((node, i) => {
    const angle = (i / n) * Math.PI * 2 - Math.PI / 2
    const radius = 230 + ((i * 37) % 70)
    pos[node.id] = { x: Math.cos(angle) * radius * 1.35, y: Math.sin(angle) * radius * 0.85 }
  })
  const k = 160
  const ids = list.map((x) => x.id)
  const idSet = new Set(ids)
  const validEdges = edgeList.filter((e) => idSet.has(e.source) && idSet.has(e.target))
  // 2. 迭代：节点两两斥力 + 边两端引力 + 向中心的重力，每步位移受「温度」限幅（模拟退火，末段趋近冻结）
  const ITER = 300
  for (let iter = 0; iter < ITER; iter++) {
    const disp: Record<string, { x: number; y: number }> = {}
    ids.forEach((id) => (disp[id] = { x: 0, y: 0 }))
    for (let i = 0; i < n; i++) {
      for (let j = i + 1; j < n; j++) {
        const a = pos[ids[i]]
        const b = pos[ids[j]]
        let dx = a.x - b.x
        let dy = a.y - b.y
        let d = Math.hypot(dx, dy)
        if (d < 0.01) {
          // 完全重合时给一个确定性的微小偏移，避免除零
          dx = 0.01 * (i + 1)
          dy = 0.01 * (j + 1)
          d = Math.hypot(dx, dy)
        }
        const f = (k * k) / d
        disp[ids[i]].x += (dx / d) * f
        disp[ids[i]].y += (dy / d) * f
        disp[ids[j]].x -= (dx / d) * f
        disp[ids[j]].y -= (dy / d) * f
      }
    }
    validEdges.forEach((e) => {
      const a = pos[e.source]
      const b = pos[e.target]
      const dx = a.x - b.x
      const dy = a.y - b.y
      const d = Math.hypot(dx, dy) || 0.01
      const f = (d * d) / k
      disp[e.source].x -= (dx / d) * f
      disp[e.source].y -= (dy / d) * f
      disp[e.target].x += (dx / d) * f
      disp[e.target].y += (dy / d) * f
    })
    const temp = Math.max(0.5, 80 * (1 - iter / ITER))
    ids.forEach((id) => {
      const p = pos[id]
      const dd = disp[id]
      dd.x -= p.x * 0.03
      dd.y -= p.y * 0.03
      const len = Math.hypot(dd.x, dd.y) || 1
      const step = Math.min(len, temp)
      p.x += (dd.x / len) * step
      p.y += (dd.y / len) * step
    })
  }
  // 3. 归一化：把力导向结果等比缩放到 920×520 的目标区域内并居中，避免斥力把坐标推得过大导致节点过小
  const xs = ids.map((id) => pos[id].x)
  const ys = ids.map((id) => pos[id].y)
  const minX = Math.min(...xs)
  const maxX = Math.max(...xs)
  const minY = Math.min(...ys)
  const maxY = Math.max(...ys)
  const spanX = Math.max(maxX - minX, 1)
  const spanY = Math.max(maxY - minY, 1)
  const scale = Math.min(920 / spanX, 520 / spanY)
  const cx0 = (minX + maxX) / 2
  const cy0 = (minY + maxY) / 2
  ids.forEach((id) => {
    pos[id].x = (pos[id].x - cx0) * scale
    pos[id].y = (pos[id].y - cy0) * scale
  })
  // 4. 碰撞消解：距离小于 86 的节点对互相推开，保证圆形节点、标签与端口留出足够空间
  const minDist = 86
  for (let round = 0; round < 80; round++) {
    for (let i = 0; i < n; i++) {
      for (let j = i + 1; j < n; j++) {
        const a = pos[ids[i]]
        const b = pos[ids[j]]
        let dx = b.x - a.x
        let dy = b.y - a.y
        let d = Math.hypot(dx, dy)
        if (d < 0.01) {
          dx = 0.01
          dy = 0
          d = 0.01
        }
        if (d < minDist) {
          const push = (minDist - d) / 2
          a.x -= (dx / d) * push
          a.y -= (dy / d) * push
          b.x += (dx / d) * push
          b.y += (dy / d) * push
        }
      }
    }
  }
  return pos
}

// 实例图谱分层布局：按有向边做最长路径分层（列），列内按行均匀分布，贴近原型「客户→项目→点位→设备→告警→工单」的列式观感
function computeInstanceLayout(list: any[], edgeList: any[]) {
  const pos: Record<string, { x: number; y: number }> = {}
  if (!list.length) return pos
  const ids = list.map((n) => n.id)
  const idSet = new Set(ids)
  const nodeById = new Map(list.map((n) => [n.id, n]))
  const validEdges = edgeList.filter((e) => idSet.has(e.source) && idSet.has(e.target))
  const out: Record<string, string[]> = {}
  const preds: Record<string, string[]> = {}
  const indeg: Record<string, number> = {}
  const outdeg: Record<string, number> = {}
  ids.forEach((id) => {
    out[id] = []
    preds[id] = []
    indeg[id] = 0
    outdeg[id] = 0
  })
  validEdges.forEach((e) => {
    out[e.source].push(e.target)
    preds[e.target].push(e.source)
    indeg[e.target]++
    outdeg[e.source]++
  })
  // 1. Kahn 拓扑排序求最长路径层级：入度为 0 的节点在第 0 列
  const layer: Record<string, number> = {}
  const deg = { ...indeg }
  const queue: string[] = []
  ids.forEach((id) => {
    if (deg[id] === 0) {
      layer[id] = 0
      queue.push(id)
    }
  })
  while (queue.length) {
    const u = queue.shift() as string
    out[u].forEach((v) => {
      const cand = layer[u] + 1
      if (layer[v] === undefined || cand > layer[v]) layer[v] = cand
      deg[v]--
      if (deg[v] === 0) queue.push(v)
    })
  }
  let maxLayer = 0
  ids.forEach((id) => {
    if (layer[id] !== undefined) maxLayer = Math.max(maxLayer, layer[id])
  })
  // 2. 环上的节点（Kahn 无法消解）按已知前驱层级递推，兜底放到最后一列
  let remain = ids.filter((id) => layer[id] === undefined)
  let guard = 0
  while (remain.length && guard < 20) {
    guard++
    const next: string[] = []
    remain.forEach((id) => {
      const known = preds[id].filter((p) => layer[p] !== undefined).map((p) => layer[p])
      if (known.length) {
        layer[id] = Math.max(...known) + 1
        maxLayer = Math.max(maxLayer, layer[id])
      } else {
        next.push(id)
      }
    })
    if (next.length === remain.length) {
      next.forEach((id) => (layer[id] = maxLayer + 1))
      maxLayer++
      remain = []
    } else {
      remain = next
    }
  }
  // 3. 孤立节点：优先放到同类型节点所在的主要层级，找不到同类型则放到最后一列
  const typeLayers: Record<string, Record<number, number>> = {}
  ids.forEach((id) => {
    if ((indeg[id] || 0) === 0 && (outdeg[id] || 0) === 0) return
    const t = String(nodeById.get(id)?.type || '')
    if (!typeLayers[t]) typeLayers[t] = {}
    typeLayers[t][layer[id]] = (typeLayers[t][layer[id]] || 0) + 1
  })
  ids.forEach((id) => {
    if ((indeg[id] || 0) === 0 && (outdeg[id] || 0) === 0) {
      const t = String(nodeById.get(id)?.type || '')
      const counts = typeLayers[t]
      if (counts) {
        let best = 0
        let bestCnt = -1
        Object.keys(counts).forEach((lv) => {
          if (counts[Number(lv)] > bestCnt) {
            best = Number(lv)
            bestCnt = counts[Number(lv)]
          }
        })
        layer[id] = best
      } else {
        layer[id] = maxLayer
      }
    }
  })
  // 4. 分列摆放：x 按层级等距，y 在列内以中心对称均匀分布
  const columns: Record<number, string[]> = {}
  ids.forEach((id) => {
    const lv = layer[id] ?? 0
    if (!columns[lv]) columns[lv] = []
    columns[lv].push(id)
  })
  const levels = Object.keys(columns)
    .map(Number)
    .sort((a, b) => a - b)
  const colGap = 215
  const rowGap = 66
  levels.forEach((lv, ci) => {
    const col = columns[lv]
    col.forEach((id, ri) => {
      pos[id] = { x: ci * colGap, y: (ri - (col.length - 1) / 2) * rowGap }
    })
  })
  return pos
}

// 全量重排：按当前模式计算布局坐标，替换 positions
function applyFullLayout() {
  positions.value =
    mode.value === 'concept'
      ? computeConceptLayout(rawNodes.value, rawEdges.value)
      : computeInstanceLayout(rawNodes.value, rawEdges.value)
}

/* ============ 视口变换（平移/缩放/适应画布） ============ */
// 设置视口（写回响应式 viewBox）
function setViewBox(x: number, y: number, w: number, h: number) {
  viewBox.x = x
  viewBox.y = y
  viewBox.w = w
  viewBox.h = h
}

// 以画布像素坐标 (px, py) 为锚点缩放 factor 倍，同时限制缩放范围 320~3200
function zoomAt(factor: number, px: number, py: number) {
  const rect = svgEl.value?.getBoundingClientRect()
  const cw = rect?.width || 900
  const ch = rect?.height || 560
  const nextW = Math.max(320, Math.min(3200, viewBox.w * factor))
  const ratio = viewBox.h / viewBox.w
  const nextH = nextW * ratio
  const rx = px / cw
  const ry = py / ch
  setViewBox(viewBox.x + (viewBox.w - nextW) * rx, viewBox.y + (viewBox.h - nextH) * ry, nextW, nextH)
}

// 按画布像素位移平移视口（工具栏左右移按钮使用）
function panBy(dx: number, dy: number) {
  const rect = svgEl.value?.getBoundingClientRect()
  const cw = rect?.width || 900
  const ch = rect?.height || 560
  setViewBox(viewBox.x - dx * (viewBox.w / cw), viewBox.y - dy * (viewBox.h / ch), viewBox.w, viewBox.h)
}

// 适应画布：根据全部节点包围盒 + 留白计算视口，并按画布实际宽高比扩展，保证不裁切不留大片空白
function fitView() {
  const list = nodeViews.value
  if (!list.length) {
    setViewBox(0, 0, 1200, 760)
    return
  }
  let minX = Infinity
  let maxX = -Infinity
  let minY = Infinity
  let maxY = -Infinity
  list.forEach((n) => {
    const hw = n.shape === 'circle' ? n.r + 26 : 78
    const hh = n.shape === 'circle' ? n.r + 26 : 34
    minX = Math.min(minX, n.x - hw)
    maxX = Math.max(maxX, n.x + hw)
    minY = Math.min(minY, n.y - hh)
    maxY = Math.max(maxY, n.y + hh)
  })
  const pad = 60
  let w = Math.max(420, maxX - minX + pad * 2)
  let h = Math.max(300, maxY - minY + pad * 2)
  const rect = svgEl.value?.getBoundingClientRect()
  // 画布宽高比限制在 1.1~2.4：过窄时按最小宽高比扩展视口，避免 viewBox 被拉得过高导致节点整体缩小
  const rawAr = rect && rect.width > 0 && rect.height > 0 ? rect.width / rect.height : 1200 / 760
  const ar = Math.min(2.4, Math.max(1.1, rawAr))
  if (w / h < ar) w = h * ar
  else h = w / ar
  setViewBox((minX + maxX) / 2 - w / 2, (minY + maxY) / 2 - h / 2, w, h)
}

// 将指定节点居中显示（保持当前缩放比例）
function centerOn(id: string) {
  const n = nodeMap.value.get(id)
  if (!n) return
  setViewBox(n.x - viewBox.w / 2, n.y - viewBox.h / 2, viewBox.w, viewBox.h)
}

// 屏幕坐标 → SVG 世界坐标：优先使用 getScreenCTM（自动兼容 preserveAspectRatio），失败时按矩形比例换算
function svgPoint(evt: MouseEvent | PointerEvent | WheelEvent) {
  const svg = svgEl.value
  if (svg) {
    try {
      const pt = svg.createSVGPoint()
      pt.x = evt.clientX
      pt.y = evt.clientY
      const ctm = svg.getScreenCTM()
      if (ctm) {
        const p = pt.matrixTransform(ctm.inverse())
        return { x: p.x, y: p.y }
      }
    } catch {
      // 忽略异常，走下方手动换算兜底
    }
    const r = svg.getBoundingClientRect()
    return {
      x: viewBox.x + ((evt.clientX - r.left) / (r.width || 900)) * viewBox.w,
      y: viewBox.y + ((evt.clientY - r.top) / (r.height || 560)) * viewBox.h,
    }
  }
  return { x: 0, y: 0 }
}

/* ============ 指针交互（拖节点 / 平移 / 框选 / 拉线建边） ============ */
// 捕获指针：拖拽期间即使指针移出画布也能持续收到 move/up 事件
function capturePointer(evt: PointerEvent) {
  try {
    svgEl.value?.setPointerCapture(evt.pointerId)
  } catch {
    // 部分环境不支持指针捕获，忽略即可
  }
}

// 画布空白处按下：Shift 进入框选，否则进入平移
function onSvgPointerDown(evt: PointerEvent) {
  if (evt.button !== 0) return
  const p = svgPoint(evt)
  if (evt.shiftKey) {
    dragState = { type: 'box', sx: p.x, sy: p.y, moved: false }
    selBox.active = true
    selBox.x = p.x
    selBox.y = p.y
    selBox.w = 0
    selBox.h = 0
  } else {
    dragState = { type: 'pan', cx: evt.clientX, cy: evt.clientY, vx: viewBox.x, vy: viewBox.y, moved: false }
    panning.value = true
  }
  capturePointer(evt)
  evt.preventDefault()
}

// 节点按下：记录初始世界坐标与节点原坐标，进入拖拽（未移动则抬起时视为点击选中）
function onNodePointerDown(evt: PointerEvent, n: any) {
  if (evt.button !== 0) return
  const p = svgPoint(evt)
  const pos = positions.value[n.id] || { x: n.x, y: n.y }
  dragState = { type: 'node', id: n.id, sx: p.x, sy: p.y, ox: pos.x, oy: pos.y, moved: false }
  capturePointer(evt)
  evt.preventDefault()
}

// 端口按下：从节点右侧端口拉出临时虚线，松开时落在另一节点上则弹出建边弹窗
function onPortPointerDown(evt: PointerEvent, n: any) {
  if (evt.button !== 0) return
  const p = svgPoint(evt)
  dragState = { type: 'link', id: n.id, sx: n.x + n.portX, sy: n.y, moved: false }
  tempLink.active = true
  tempLink.x1 = n.x + n.portX
  tempLink.y1 = n.y
  tempLink.x2 = p.x
  tempLink.y2 = p.y
  capturePointer(evt)
  evt.preventDefault()
}

// 指针移动：按拖拽类型分别处理节点移动、画布平移、临时连线、框选矩形
function onPointerMove(evt: PointerEvent) {
  if (!dragState) return
  const p = svgPoint(evt)
  const d = dragState
  if (d.type === 'node') {
    const pos = positions.value[d.id as string]
    if (!pos) return
    const dx = p.x - (d.sx as number)
    const dy = p.y - (d.sy as number)
    if (Math.abs(dx) > 2 || Math.abs(dy) > 2) d.moved = true
    pos.x = Math.round((d.ox as number) + dx)
    pos.y = Math.round((d.oy as number) + dy)
  } else if (d.type === 'pan') {
    const dx = evt.clientX - (d.cx as number)
    const dy = evt.clientY - (d.cy as number)
    if (Math.abs(dx) > 2 || Math.abs(dy) > 2) d.moved = true
    const rect = svgEl.value?.getBoundingClientRect()
    const cw = rect?.width || 900
    const ch = rect?.height || 560
    // 以按下瞬间的 viewBox 为基准换算，避免累计误差
    setViewBox(
      (d.vx as number) - dx * (viewBox.w / cw),
      (d.vy as number) - dy * (viewBox.h / ch),
      viewBox.w,
      viewBox.h
    )
  } else if (d.type === 'link') {
    tempLink.x2 = p.x
    tempLink.y2 = p.y
    if (Math.abs(p.x - (d.sx as number)) > 2 || Math.abs(p.y - (d.sy as number)) > 2) d.moved = true
  } else if (d.type === 'box') {
    selBox.x = Math.min(d.sx as number, p.x)
    selBox.y = Math.min(d.sy as number, p.y)
    selBox.w = Math.abs(p.x - (d.sx as number))
    selBox.h = Math.abs(p.y - (d.sy as number))
    d.moved = true
  }
}

// 指针抬起：结束拖拽并按类型收尾（点击选中 / 空白清选 / 框选高亮 / 拉线建边）
function onPointerUp(evt: PointerEvent) {
  if (!dragState) return
  const d = dragState
  dragState = null
  panning.value = false
  tempLink.active = false
  selBox.active = false
  try {
    svgEl.value?.releasePointerCapture(evt.pointerId)
  } catch {
    // 忽略释放失败
  }
  if (d.type === 'node') {
    // 未发生明显位移 → 视为点击节点
    if (!d.moved) selectNode(d.id as string)
  } else if (d.type === 'pan') {
    // 空白处点击（未拖动）→ 取消选中
    if (!d.moved) clearSelection()
  } else if (d.type === 'box') {
    // 框选：高亮矩形范围内的节点
    const hit = nodeViews.value.filter(
      (n) => n.x >= selBox.x && n.x <= selBox.x + selBox.w && n.y >= selBox.y && n.y <= selBox.y + selBox.h
    )
    multiSet.value = new Set(hit.map((n) => n.id))
    if (hit.length) ElMessage.success(`已框选 ${hit.length} 个节点`)
  } else if (d.type === 'link') {
    // 拉线：通过 elementFromPoint 找到指针下方节点（指针捕获期间 event.target 恒为 svg）
    const el = document.elementFromPoint(evt.clientX, evt.clientY) as HTMLElement | null
    const group = el?.closest?.('.gw-node') as HTMLElement | null
    const targetId = group?.getAttribute('data-id') || ''
    if (targetId && targetId !== d.id) openLinkModal(d.id as string, targetId)
  }
}

// 滚轮缩放：以指针位置为锚点
function onWheel(evt: WheelEvent) {
  const rect = svgEl.value?.getBoundingClientRect()
  if (!rect) return
  zoomAt(evt.deltaY > 0 ? 1.1 : 0.9, evt.clientX - rect.left, evt.clientY - rect.top)
}

// 点击小地图：把点击位置换算成世界坐标并居中视口
function onMiniClick(evt: MouseEvent) {
  const mini = miniEl.value
  if (!mini) return
  const rect = mini.getBoundingClientRect()
  const mm = miniMap.value
  const px = ((evt.clientX - rect.left) / (rect.width || 172)) * 172
  const py = ((evt.clientY - rect.top) / (rect.height || 108)) * 108
  const wx = (px - mm.ox) / (mm.s || 1)
  const wy = (py - mm.oy) / (mm.s || 1)
  setViewBox(wx - viewBox.w / 2, wy - viewBox.h / 2, viewBox.w, viewBox.h)
}

/* ============ 画布工具栏动作 ============ */
// 工具栏按钮分发：缩放、全屏、平移、适应画布、导出、重置、搜索定位
function toolAction(name: string) {
  const rect = svgEl.value?.getBoundingClientRect()
  const cw = rect?.width || 900
  const ch = rect?.height || 560
  if (name === 'zoomout') zoomAt(1.18, cw / 2, ch / 2)
  else if (name === 'zoomin') zoomAt(0.85, cw / 2, ch / 2)
  else if (name === 'left') panBy(70, 0)
  else if (name === 'right') panBy(-70, 0)
  else if (name === 'fit') {
    fitView()
    ElMessage.success('已适应画布')
  } else if (name === 'reset') resetView()
  else if (name === 'search') {
    searchInputEl.value?.focus()
    ElMessage.info('请在筛选栏输入名称、标识或属性值')
  } else if (name === 'full') toggleFullscreen()
  else if (name === 'export') exportSvg()
}

// 切换画布全屏（再次触发则退出）
async function toggleFullscreen() {
  const el = wrapEl.value
  if (!el) return
  try {
    if (document.fullscreenElement) await document.exitFullscreen()
    else await el.requestFullscreen()
  } catch {
    ElMessage.warning('当前环境不支持全屏')
  }
}

// 导出当前图谱为独立 SVG 文件：克隆画布并把关键样式内嵌，保证脱离页面样式也能正常显示
function exportSvg() {
  const svg = svgEl.value
  if (!svg) return
  const clone = svg.cloneNode(true) as SVGSVGElement
  clone.setAttribute('xmlns', 'http://www.w3.org/2000/svg')
  clone.setAttribute('width', '1200')
  clone.setAttribute('height', '760')
  // 内嵌最小样式集，覆盖边、标签、节点外圈、标题与端口
  const style = document.createElementNS('http://www.w3.org/2000/svg', 'style')
  style.textContent = `
    .gw-edge{fill:none;stroke:rgba(163,177,232,.45);stroke-width:1.35}
    .gw-edge.hl{stroke:#9C8CFF;stroke-width:2.4}
    .gw-edge.path{stroke:#FF6B6B;stroke-width:3;stroke-dasharray:7 6}
    .gw-edge-hit{display:none}
    .gw-elbl{fill:#96A2CA;font-size:10.5px;paint-order:stroke;stroke:#12162C;stroke-width:3px}
    .gw-elbl.hl{fill:#D6CFFF}
    .gw-node .glow{opacity:.26}
    .gw-node .ring{fill:none;stroke:rgba(170,182,240,.45);stroke-width:1.2;opacity:.7}
    .gw-node.sel .ring{stroke:#FFC857;stroke-width:2.6;opacity:1}
    .gw-node.near .ring{stroke:#9B8CFF;stroke-width:2;opacity:.95}
    .gw-node.onpath .ring{stroke:#FF6B6B;stroke-width:2.6;opacity:1}
    .gw-node.dim{opacity:.16}
    .gw-node .cap{fill:rgba(22,28,56,.94);stroke-width:1.5}
    .gw-node .captext{fill:#fff;font-size:12px;font-weight:600}
    .gw-node .subtext{fill:#A8B4DC;font-size:9.5px}
    .gw-port{fill:#0E1329;stroke:#A99BFF;stroke-width:2;opacity:.8}
  `
  clone.insertBefore(style, clone.firstChild)
  const blob = new Blob([clone.outerHTML], { type: 'image/svg+xml;charset=utf-8' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = (mode.value === 'concept' ? '知识图谱-概念层' : '图谱探索-实例层') + '.svg'
  a.click()
  setTimeout(() => URL.revokeObjectURL(a.href), 1000)
  ElMessage.success('已导出当前图谱（SVG）')
}

/* ============ 选中、高亮与筛选交互 ============ */
// 选中节点：记录选中 id，清空边选中与路径高亮，重置详情标签页
function selectNode(id: string) {
  selectedNodeId.value = id
  selectedEdge.value = null
  edgeDef.value = null
  edgeDefError.value = ''
  pathResult.value = null
  multiSet.value = new Set()
  detailTab.value = 'attr'
}

// 选中边：记录原始边对象并异步查询本体关系定义
function selectEdge(ev: any) {
  selectedEdge.value = ev.raw
  selectedNodeId.value = ''
  edgeDef.value = null
  edgeDefError.value = ''
  loadEdgeDefinition(String(ev.relationKey || ev.raw?.relationKey || ''))
}

// 查询关系定义：GET /api/graph/edge-definition，失败时记录错误文案供详情面板展示
async function loadEdgeDefinition(key: string) {
  if (!key) {
    edgeDefError.value = '该关系缺少关系标识，无法查询本体定义'
    return
  }
  try {
    edgeDef.value = await http.get('/api/graph/edge-definition', { relationKey: key })
  } catch (e: any) {
    edgeDefError.value = e?.message || '关系定义查询失败'
  }
}

// 清空当前选中（不改变路径高亮）
function clearSelection() {
  selectedNodeId.value = ''
  selectedEdge.value = null
  edgeDef.value = null
  edgeDefError.value = ''
}

// 定位匹配节点：唯一匹配时选中并居中，多个匹配时批量高亮
function focusMatches() {
  const matched = nodeViews.value.filter((n) => matchedIds.value.has(n.id))
  if (!matched.length) {
    ElMessage.warning('未匹配到节点，请调整筛选条件')
    return
  }
  if (matched.length === 1) {
    selectNode(matched[0].id)
    centerOn(matched[0].id)
    ElMessage.success(`已定位到：${matched[0].label}`)
  } else {
    multiSet.value = new Set(matched.map((n) => n.id))
    ElMessage.success(`已高亮 ${matched.length} 个匹配节点`)
  }
}

// 重置筛选与选中：清空搜索/分类/能源形态/层级/选中/路径；实例模式若设置了类型过滤则重新拉取全量
function resetView() {
  searchText.value = ''
  kindFilter.value = 'all'
  energyFilter.value = 'all'
  depthFilter.value = '2'
  selectedNodeId.value = ''
  selectedEdge.value = null
  edgeDef.value = null
  edgeDefError.value = ''
  pathResult.value = null
  multiSet.value = new Set()
  if (mode.value === 'instance' && typeFilter.value) {
    typeFilter.value = ''
    loadGraph()
  } else {
    nextTick(() => fitView())
  }
  ElMessage.success('已重置筛选与选中状态')
}

// 跳转到本体模型构建页面查看本体定义
function goOntology() {
  router.push('/ontology')
}

/* ============ 数据加载与合并 ============ */
// 并行加载元数据：本体对象类型、对象关系与三元组统计，单项失败不影响其他项
async function loadMeta() {
  try {
    const [o, r, s] = await Promise.allSettled([
      http.get('/api/ontology/objects'),
      http.get('/api/ontology/relations'),
      http.get('/api/graph/stats'),
    ])
    if (o.status === 'fulfilled') objects.value = o.value || []
    if (r.status === 'fulfilled') relations.value = r.value || []
    if (s.status === 'fulfilled') stats.value = s.value || { triples: 0 }
  } catch {
    // 元数据加载失败不影响画布主流程
  }
}

// 加载图谱数据：概念模式调用 /api/graph/concept；实例模式调用 /api/graph/instances（按类型过滤、最多 300 节点）
async function loadGraph() {
  loading.value = true
  try {
    let data: any
    if (mode.value === 'concept') {
      data = await http.get('/api/graph/concept')
    } else {
      data = await http.get('/api/graph/instances', { types: typeFilter.value || undefined, limit: 300 })
    }
    rawNodes.value = data?.nodes || []
    rawEdges.value = data?.edges || []
    // 记录过滤前总数（实例模式）或当前总数（概念模式）
    if (mode.value === 'instance') {
      graphTotals.value = {
        nodes: Number(data?.totalNodes ?? rawNodes.value.length),
        edges: Number(data?.totalEdges ?? rawEdges.value.length),
      }
    } else {
      graphTotals.value = { nodes: rawNodes.value.length, edges: rawEdges.value.length }
    }
    // 清理已不存在的选中节点/边、路径端点与多选状态
    if (selectedNodeId.value && !rawNodes.value.some((n: any) => n.id === selectedNodeId.value)) selectedNodeId.value = ''
    if (selectedEdge.value && !rawEdges.value.some((e: any) => e.id === selectedEdge.value.id)) selectedEdge.value = null
    pathResult.value = null
    if (pathFrom.value && !rawNodes.value.some((n: any) => n.id === pathFrom.value)) pathFrom.value = ''
    if (pathTo.value && !rawNodes.value.some((n: any) => n.id === pathTo.value)) pathTo.value = ''
    multiSet.value = new Set()
    // 概念分类过滤值若在新数据中不存在，回退为全部分类
    if (mode.value === 'concept' && kindFilter.value !== 'all' && !conceptCategoryMap.value[kindFilter.value]) {
      kindFilter.value = 'all'
    }
    // 重新计算布局并等待 DOM 更新后适应画布
    applyFullLayout()
    await nextTick()
    fitView()
  } catch (e: any) {
    ElMessage.error(e?.message || '图谱加载失败')
    rawNodes.value = []
    rawEdges.value = []
    positions.value = {}
  } finally {
    loading.value = false
  }
}

// 切换概念/实例视图：重置筛选与选中状态后重新加载对应图谱
function switchMode(m: 'concept' | 'instance') {
  if (mode.value === m) return
  mode.value = m
  selectedNodeId.value = ''
  selectedEdge.value = null
  edgeDef.value = null
  edgeDefError.value = ''
  pathResult.value = null
  multiSet.value = new Set()
  searchText.value = ''
  kindFilter.value = 'all'
  energyFilter.value = 'all'
  depthFilter.value = '2'
  typeFilter.value = ''
  loadGraph()
}

// 将新节点/边合并进当前画布（展开邻居、路径补齐使用）：已有节点保持原坐标，新节点围绕邻居锚点环形摆放
function mergeIntoGraph(nodes: any[], edges: any[], anchorId?: string) {
  const nodeMapNew = new Map(rawNodes.value.map((n: any) => [n.id, n]))
  const edgeMapNew = new Map(rawEdges.value.map((e: any) => [e.id, e]))
  const freshNodes = nodes.filter((n: any) => !nodeMapNew.has(n.id))
  nodes.forEach((n: any) => nodeMapNew.set(n.id, n))
  edges.forEach((e: any) => edgeMapNew.set(e.id, e))
  const nextPositions = { ...positions.value }
  freshNodes.forEach((n: any, idx: number) => {
    // 1. 优先找新节点在当前画布中已定位的邻居作为锚点
    let anchor: { x: number; y: number } | null = null
    const linked = Array.from(edgeMapNew.values()).filter((e: any) => e.source === n.id || e.target === n.id)
    for (const e of linked) {
      const otherId = e.source === n.id ? e.target : e.source
      if (nextPositions[otherId]) {
        anchor = nextPositions[otherId]
        break
      }
    }
    // 2. 找不到邻居时回退到传入的锚点（如展开中心节点）
    if (!anchor && anchorId && nextPositions[anchorId]) anchor = nextPositions[anchorId]
    if (anchor) {
      // 3. 以锚点为中心按扇形角度错开摆放，避免多个新节点重叠
      const angle = -Math.PI / 4 + idx * ((Math.PI * 2) / Math.max(freshNodes.length, 4))
      nextPositions[n.id] = {
        x: Math.round(anchor.x + Math.cos(angle) * 190),
        y: Math.round(anchor.y + Math.sin(angle) * 130),
      }
    } else {
      // 4. 无锚点时放在画布中部备用位置
      nextPositions[n.id] = { x: 420 + idx * 120, y: 300 + (idx % 2) * 90 }
    }
  })
  rawNodes.value = Array.from(nodeMapNew.values())
  rawEdges.value = Array.from(edgeMapNew.values())
  positions.value = nextPositions
}

/* ============ 展开邻居与路径查询 ============ */
// 展开一度邻居：概念模式直接高亮已有邻居；实例模式调用 /api/graph/expand 拉取邻居并合并到画布
async function expandSelected() {
  const selId = selectedNodeId.value
  if (!selId) {
    ElMessage.warning('请先点击选择一个节点')
    return
  }
  if (mode.value === 'concept') {
    // 概念图谱已包含完整 Schema，直接在画布高亮一度邻居
    multiSet.value = new Set(neighborSet.value)
    ElMessage.success(`已展开 ${multiSet.value.size} 个一度邻居`)
    return
  }
  busy.value = true
  try {
    const data = await http.post('/api/graph/expand', { nodeId: selId })
    const nodes = data?.nodes || []
    const edges = data?.edges || []
    mergeIntoGraph(nodes, edges, selId)
    multiSet.value = new Set(neighborSet.value)
    await nextTick()
    ElMessage.success(`已展开一度邻居：合并节点 ${nodes.length} 个、关系 ${edges.length} 条`)
  } catch (e: any) {
    ElMessage.error(e?.message || '展开失败')
  } finally {
    busy.value = false
  }
}

// 将节点设为路径起点（from）或终点（to），并清空上一次路径结果
function setEndpoint(which: 'from' | 'to', id: string) {
  if (which === 'from') pathFrom.value = id
  else pathTo.value = id
  pathResult.value = null
  const label = nodeMap.value.get(id)?.label || id
  ElMessage.success(which === 'from' ? `已设为路径起点：${label}` : `已设为路径终点：${label}`)
}

// 查询最短路径：GET /api/graph/path；找到后把路径上被过滤隐藏的节点/边合并回画布，确保整条链路高亮可见
async function queryPath() {
  if (!pathFrom.value || !pathTo.value) {
    ElMessage.warning('请选择起点与终点节点')
    return
  }
  busy.value = true
  try {
    const res = await http.get('/api/graph/path', { from: pathFrom.value, to: pathTo.value })
    pathResult.value = res
    if (res?.found) {
      const nodeIds = new Set(rawNodes.value.map((n: any) => n.id))
      const missingNodes = (res.nodes || []).filter((n: any) => !nodeIds.has(n.id))
      const edgeIds = new Set(rawEdges.value.map((e: any) => e.id))
      const missingEdges = (res.edges || []).filter((e: any) => !edgeIds.has(e.id))
      if (missingNodes.length || missingEdges.length) mergeIntoGraph(missingNodes, missingEdges, pathFrom.value)
      ElMessage.success(`已找到最短路径：${res.edges?.length ?? 0} 跳`)
    } else {
      ElMessage.warning(res?.message || '未找到两者之间的可达路径')
    }
  } catch (e: any) {
    ElMessage.error(e?.message || '路径查询失败')
  } finally {
    busy.value = false
  }
}

// 路径文本中第 index 条边的展示名称
function pathEdgeLabel(index: number) {
  const e = pathResult.value?.edges?.[index]
  return e ? e.label || e.relationKey || '关联' : '关联'
}

// 清除路径查询：重置起终点与结果，画布路径高亮随计算结果自动消失
function clearPath() {
  pathFrom.value = ''
  pathTo.value = ''
  pathResult.value = null
}

/* ============ 新增节点 / 新增关系 ============ */
// 打开新增节点弹窗：概念模式下先切换到实例探索（节点写入租户 ABox 实例层），再预填默认表单
function openNodeModal() {
  if (!objects.value.length) {
    ElMessage.warning('尚未加载本体对象类型')
    return
  }
  if (mode.value !== 'instance') {
    ElMessage.info('新增节点写入实例层，已切换到实例探索')
    mode.value = 'instance'
    selectedNodeId.value = ''
    selectedEdge.value = null
    searchText.value = ''
    kindFilter.value = 'all'
    typeFilter.value = ''
    loadGraph()
  }
  nodeForm.type = objects.value.find((o) => o.code === 'Device')?.code || objects.value[0].code
  nodeForm.id = `node_${Date.now().toString().slice(-6)}`
  nodeForm.label = ''
  nodeForm.status = '运行'
  nodeForm.propsText = ''
  nodeModal.value = true
}

// 提交新增节点：校验必填项与扩展属性 JSON，POST /api/graph/nodes 写入租户 ABox，成功后重新加载图谱
async function submitNode() {
  if (!nodeForm.type) {
    ElMessage.warning('请选择对象类型')
    return
  }
  if (!nodeForm.id.trim() || !nodeForm.label.trim()) {
    ElMessage.warning('请填写节点标识与名称')
    return
  }
  let extra: any = {}
  if (nodeForm.propsText.trim()) {
    try {
      extra = JSON.parse(nodeForm.propsText)
      if (typeof extra !== 'object' || Array.isArray(extra)) throw new Error('not object')
    } catch {
      ElMessage.error('扩展属性必须是合法的 JSON 对象')
      return
    }
  }
  busy.value = true
  try {
    await http.post('/api/graph/nodes', {
      type: nodeForm.type,
      id: nodeForm.id.trim(),
      label: nodeForm.label.trim(),
      name: nodeForm.label.trim(),
      status: nodeForm.status.trim(),
      props: { ...extra, name: nodeForm.label.trim(), status: nodeForm.status.trim() },
    })
    ElMessage.success('节点写入成功')
    nodeModal.value = false
    await loadGraph()
  } catch (e: any) {
    ElMessage.error(e?.message || '节点写入失败')
  } finally {
    busy.value = false
  }
}

// 打开新增关系弹窗：仅实例模式且画布有节点时可用，若已选中节点则预填为起点
function openEdgeModal() {
  if (mode.value !== 'instance') {
    ElMessage.warning('请切换到实例探索后新增关系')
    return
  }
  if (!rawNodes.value.length) {
    ElMessage.warning('当前画布暂无可选节点')
    return
  }
  edgeForm.source = selectedNodeId.value || ''
  edgeForm.target = ''
  edgeForm.relationKey = ''
  edgeModal.value = true
}

// 端口拉线松开后打开建边弹窗并预填起终点：概念图谱不支持在此创建关系
function openLinkModal(sourceId: string, targetId: string) {
  if (mode.value !== 'instance') {
    ElMessage.info('概念图谱中的关系由本体定义生成，请在实例探索中从端口拖线创建实例关系')
    return
  }
  edgeForm.source = sourceId
  edgeForm.target = targetId
  edgeForm.relationKey = ''
  edgeModal.value = true
}

// 提交新增关系：校验起点/终点/关系定义，POST /api/graph/edges 写入（后端校验定义域与值域），成功后重新加载图谱
async function submitEdge() {
  if (!edgeForm.source || !edgeForm.target || !edgeForm.relationKey) {
    ElMessage.warning('请选择起点、终点与关系定义')
    return
  }
  busy.value = true
  try {
    await http.post('/api/graph/edges', {
      source: edgeForm.source,
      target: edgeForm.target,
      relationKey: edgeForm.relationKey,
    })
    ElMessage.success('关系写入成功（已通过本体定义域/值域校验）')
    edgeModal.value = false
    await loadGraph()
  } catch (e: any) {
    ElMessage.error(e?.message || '关系写入失败')
  } finally {
    busy.value = false
  }
}

/* ============ SPARQL 只读查询 ============ */
// SPARQL 默认示例查询：查询 Schema 命名图中的类、标签与编码（显式声明 om 前缀，避免查询报错）
const defaultSparql = `PREFIX owl: <http://www.w3.org/2002/07/owl#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX om: <urn:ontology:meta#>
SELECT ?cls ?label ?code WHERE {
  GRAPH <urn:ontology:schema> {
    ?cls a owl:Class .
    OPTIONAL { ?cls rdfs:label ?label }
    OPTIONAL { ?cls om:code ?code }
  }
} LIMIT 30`

// 将 SPARQL 输入框恢复为默认示例语句
function resetSparql() {
  sparqlText.value = defaultSparql
}

// 打开 SPARQL 弹窗：恢复示例并清空上次结果
function openSparql() {
  resetSparql()
  sparqlResult.value = null
  sparqlRows.value = []
  sparqlCols.value = []
  sparqlModal.value = true
}

// 执行 SPARQL 只读查询：POST /api/graph/sparql，取第一行字段作为表格列头
async function runSparql() {
  if (!sparqlText.value.trim()) {
    ElMessage.warning('请输入 SPARQL 查询语句')
    return
  }
  busy.value = true
  try {
    const res = await http.post('/api/graph/sparql', { query: sparqlText.value })
    sparqlResult.value = res
    sparqlRows.value = res?.rows || []
    sparqlCols.value = sparqlRows.value.length ? Object.keys(sparqlRows.value[0]) : []
    ElMessage.success(`查询完成，返回 ${res?.count ?? 0} 行`)
  } catch (e: any) {
    ElMessage.error(e?.message || 'SPARQL 查询失败')
  } finally {
    busy.value = false
  }
}

/* ============ 生命周期与监听 ============ */
// 页面初始化：先加载元数据（对象类型/关系定义/三元组统计），再加载图谱并适应画布
onMounted(async () => {
  await loadMeta()
  await loadGraph()
  if (mode.value === 'concept' && route.query.concept) {
    const node = rawNodes.value.find(n => n.localId === route.query.concept)
    if (node) selectNode(node.id)
  }
})

// 打开新增关系弹窗时刷新一次元数据，确保关系定义下拉为最新
watch(edgeModal, (v) => {
  if (v && mode.value === 'instance') loadMeta()
})
</script>

<style scoped>
/* ============ 模式切换栏（对齐原型 .gw-modebar） ============ */
.gw-modebar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  background: #fff;
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 9px 13px;
  margin-bottom: 12px;
}
.gw-seg {
  display: inline-flex;
  background: #f2f0fa;
  border-radius: 8px;
  padding: 3px;
  gap: 2px;
}
.gw-seg button {
  border: 0;
  background: transparent;
  padding: 6px 15px;
  border-radius: 6px;
  font-size: 12.5px;
  color: var(--text-2);
  cursor: pointer;
  font-weight: 600;
  font-family: inherit;
}
.gw-seg button.on {
  background: #fff;
  color: var(--primary);
  box-shadow: 0 2px 7px rgba(40, 30, 80, 0.12);
}
.gw-modebar .gw-hint {
  font-size: 11.5px;
  color: var(--text-3);
  margin-left: auto;
}

/* ============ 主区域：左侧画布 + 右侧详情（对齐原型 .split 320px 详情列） ============ */
.gw-main {
  display: grid;
  /* 画布列设置 420px 下限：窗口较窄时优先保证画布可读，避免被挤压导致节点过小 */
  grid-template-columns: minmax(420px, 1fr) 320px;
  gap: 14px;
  align-items: start;
}

/* ============ 暗色 2.5D 图谱画布（对齐原型 .gw-wrap 视觉） ============ */
.gw-wrap {
  position: relative;
  background:
    radial-gradient(ellipse at 28% 12%, rgba(103, 87, 216, 0.24), transparent 55%),
    radial-gradient(ellipse at 78% 88%, rgba(24, 116, 168, 0.2), transparent 55%),
    linear-gradient(158deg, #12162c 0%, #0c1022 55%, #080b18 100%);
  border: 1px solid #2a3155;
  border-radius: 10px;
  overflow: hidden;
  min-height: 560px;
}
/* 画布网格纹理：不拦截指针事件 */
.gw-wrap:before {
  content: '';
  position: absolute;
  inset: 0;
  pointer-events: none;
  background-image:
    linear-gradient(rgba(150, 165, 235, 0.055) 1px, transparent 1px),
    linear-gradient(90deg, rgba(150, 165, 235, 0.055) 1px, transparent 1px);
  background-size: 26px 26px;
  border-radius: 10px;
}
.gw-svg {
  width: 100%;
  height: 560px;
  display: block;
  position: relative;
  z-index: 1;
  cursor: grab;
  /* 禁用浏览器默认手势，保证拖拽/框选顺滑 */
  touch-action: none;
  user-select: none;
}
.gw-svg.panning {
  cursor: grabbing;
}
.gw-wrap:fullscreen {
  min-height: 100vh;
  border-radius: 0;
}
.gw-wrap:fullscreen .gw-svg {
  height: calc(100vh - 20px);
}

/* ============ 边与标签 ============ */
.gw-edge-hit {
  fill: none;
  stroke: transparent;
  stroke-width: 14;
  cursor: pointer;
  pointer-events: stroke;
}
.gw-edge {
  fill: none;
  stroke: rgba(163, 177, 232, 0.3);
  stroke-width: 1.35;
  transition: stroke 0.18s, stroke-width 0.18s;
  pointer-events: none;
}
.gw-edge.hl {
  stroke: #9c8cff;
  stroke-width: 2.4;
}
.gw-edge.path {
  stroke: #ff6b6b;
  stroke-width: 3;
  stroke-dasharray: 7 6;
  animation: gwFlow 1s linear infinite;
}
@keyframes gwFlow {
  to {
    stroke-dashoffset: -26;
  }
}
.gw-elbl {
  fill: #96a2ca;
  font-size: 10.5px;
  pointer-events: none;
  paint-order: stroke;
  stroke: #12162c;
  stroke-width: 3px;
}
.gw-elbl.hl {
  fill: #d6cfff;
}

/* ============ 节点：发光圆形 / 胶囊卡片 ============ */
.gw-node {
  cursor: grab;
}
.gw-node.dim {
  opacity: 0.16;
}
.gw-node .glow {
  opacity: 0.26;
  filter: url(#gwGlow);
  pointer-events: none;
}
.gw-node .ring {
  fill: none;
  stroke: rgba(170, 182, 240, 0.45);
  stroke-width: 1.2;
  opacity: 0.7;
  pointer-events: none;
}
.gw-node.sel .ring {
  stroke: #ffc857;
  stroke-width: 2.6;
  opacity: 1;
}
.gw-node.near .ring {
  stroke: #9b8cff;
  stroke-width: 2;
  opacity: 0.95;
}
.gw-node.onpath .ring {
  stroke: #ff6b6b;
  stroke-width: 2.6;
  opacity: 1;
}
.gw-node .cap {
  fill: rgba(22, 28, 56, 0.94);
  stroke-width: 1.5;
}
.gw-node .captext {
  fill: #fff;
  font-size: 12px;
  font-weight: 600;
  pointer-events: none;
}
.gw-node .subtext {
  fill: #a8b4dc;
  font-size: 9.5px;
  pointer-events: none;
}
.gw-port {
  fill: #0e1329;
  stroke: #a99bff;
  stroke-width: 2;
  cursor: crosshair;
  opacity: 0.8;
}
.gw-port:hover {
  fill: #a99bff;
  opacity: 1;
}
.gw-tmpline {
  stroke: #ffc857;
  stroke-width: 2;
  stroke-dasharray: 5 4;
  fill: none;
  pointer-events: none;
}
.gw-selbox {
  fill: rgba(139, 124, 255, 0.12);
  stroke: #8b7cff;
  stroke-width: 1;
  stroke-dasharray: 4 3;
  pointer-events: none;
}

/* ============ 画布悬浮层：HUD / 工具栏 / 图例 / 小地图 ============ */
.gw-hud {
  position: absolute;
  top: 10px;
  left: 12px;
  z-index: 5;
  display: flex;
  gap: 7px;
  align-items: center;
  pointer-events: none;
  /* 右侧为工具栏预留空间，窄画布下不互相遮挡 */
  max-width: calc(100% - 300px);
  overflow: hidden;
}
.gw-chip {
  background: rgba(18, 24, 48, 0.84);
  border: 1px solid rgba(150, 165, 235, 0.22);
  color: #c4cef2;
  border-radius: 7px;
  padding: 5px 9px;
  font-size: 10.5px;
  backdrop-filter: blur(6px);
}
.gw-chip b {
  color: #fff;
  margin-left: 4px;
}
.gw-toolbar {
  position: absolute;
  top: 10px;
  right: 10px;
  display: flex;
  gap: 2px;
  background: rgba(18, 24, 48, 0.9);
  border: 1px solid rgba(150, 165, 235, 0.25);
  border-radius: 9px;
  padding: 4px;
  z-index: 6;
  backdrop-filter: blur(6px);
}
.gw-tbtn {
  width: 28px;
  height: 28px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: #b9c4ea;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
}
.gw-tbtn:hover {
  background: rgba(124, 92, 252, 0.28);
  color: #fff;
}
.gw-tbtn svg {
  width: 15px;
  height: 15px;
}
.gw-toolbar .gw-sep {
  width: 1px;
  background: rgba(150, 165, 235, 0.25);
  margin: 3px 2px;
}
.gw-legend {
  position: absolute;
  left: 12px;
  bottom: 12px;
  z-index: 5;
  background: rgba(18, 24, 48, 0.84);
  border: 1px solid rgba(150, 165, 235, 0.22);
  border-radius: 8px;
  padding: 7px 9px;
  color: #c4cef2;
  font-size: 10.5px;
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  max-width: 68%;
  pointer-events: none;
}
.gw-legend i {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-right: 3px;
}
.gw-mini {
  position: absolute;
  right: 10px;
  bottom: 10px;
  width: 172px;
  height: 108px;
  background: rgba(18, 24, 48, 0.84);
  border: 1px solid rgba(150, 165, 235, 0.22);
  border-radius: 8px;
  z-index: 5;
  overflow: hidden;
}
.gw-mini svg {
  width: 100%;
  height: 100%;
  display: block;
  cursor: crosshair;
}
.gw-loading {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  z-index: 7;
  background: rgba(18, 24, 48, 0.9);
  border: 1px solid rgba(150, 165, 235, 0.25);
  color: #c4cef2;
  border-radius: 8px;
  padding: 8px 14px;
  font-size: 12px;
}
.gw-empty {
  position: absolute;
  inset: 0;
  z-index: 4;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  color: #96a2ca;
  font-size: 12.5px;
  gap: 4px;
}

/* ============ 右侧详情面板 ============ */
.gw-detail-card {
  max-height: 560px;
  overflow-y: auto;
}
.gw-detail-head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 4px;
}
.gw-detail-head h4 {
  font-size: 14px;
  font-weight: 650;
  color: var(--text);
  word-break: break-all;
}
.gw-detail-meta {
  font-size: 11.5px;
  color: var(--text-3);
  margin-bottom: 12px;
}
.gw-prop {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  font-size: 12px;
  padding: 6px 0;
  border-bottom: 1px dashed #eeeaf7;
}
.gw-prop span {
  color: var(--text-3);
  flex: none;
}
.gw-prop b {
  color: var(--text);
  font-weight: 600;
  text-align: right;
  word-break: break-all;
}
.gw-kv {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  font-size: 11.5px;
  padding: 5px 0;
  border-bottom: 1px dashed var(--line);
}
.gw-kv span {
  color: var(--text-2);
  flex: none;
}
.gw-kv b {
  font-weight: 600;
  text-align: right;
  word-break: break-all;
  color: var(--text);
}
.gw-list-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 12px;
  padding: 6px 0;
  border-bottom: 1px dashed #eeeaf7;
}
.gw-list-row:last-child {
  border-bottom: none;
}
.gw-list-row span {
  color: var(--text-2);
}
.gw-list-row b {
  color: var(--text);
  font-weight: 600;
  text-align: right;
}
.gw-list-row.clickable {
  cursor: pointer;
  border-radius: 6px;
  padding-left: 4px;
  padding-right: 4px;
  transition: background 0.15s;
}
.gw-list-row.clickable:hover {
  background: #faf9ff;
}
.gw-list-row.clickable:hover span {
  color: var(--primary);
}
.gw-detail-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 12px;
}
.gw-tabbar {
  display: flex;
  gap: 4px;
  border-bottom: 1px solid var(--line);
  margin: 2px 0 10px;
}
.gw-tabbar button {
  border: 0;
  background: transparent;
  padding: 6px 9px;
  font-size: 11.5px;
  color: var(--text-2);
  cursor: pointer;
  border-bottom: 2px solid transparent;
  font-family: inherit;
}
.gw-tabbar button.on {
  color: var(--primary);
  border-bottom-color: var(--primary);
  font-weight: 600;
}
.gw-triple {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  flex-wrap: wrap;
  font-size: 11px;
}
.gw-triple em {
  color: var(--primary);
  font-style: normal;
}
.gw-detail-empty {
  text-align: center;
  color: var(--text-3);
  font-size: 12px;
  padding: 60px 10px;
  line-height: 1.9;
}
.mini-title small {
  font-weight: 400;
  color: var(--text-3);
  margin-left: 4px;
}

/* ============ 底部三卡 ============ */
.gw-bottom {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 14px;
  margin-top: 14px;
}
.gw-chart svg {
  width: 100%;
  height: auto;
  display: block;
}
.gw-path-form {
  display: flex;
  gap: 6px;
  align-items: center;
  margin-bottom: 8px;
  flex-wrap: wrap;
}
.gw-path-sel {
  flex: 1 1 80px;
  min-width: 0;
  height: 30px;
}
.gw-path-arrow {
  color: var(--text-3);
  flex: none;
}
.gw-pathbox {
  font-size: 11.5px;
  line-height: 1.9;
  color: var(--text-2);
  background: #fbfafe;
  border: 1px solid var(--line);
  border-radius: 8px;
  padding: 8px 10px;
  min-height: 56px;
  word-break: break-word;
}
.gw-pathbox b {
  color: var(--primary);
}
.gw-pathbox.fail {
  color: var(--red);
  background: #fff8f8;
  border-color: #f7d4d6;
}
</style>
