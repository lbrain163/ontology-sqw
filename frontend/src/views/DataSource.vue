<template>
  <!-- 数据建模与 ABox 页：数据源接入 / AI 辅助建模 / 字段映射 / 同步任务与日志 四个标签页 -->
  <div class="page modeling-page">
    <!-- 页头：标题说明、刷新按钮（loadAll）与新增数据源按钮（openDsModal） -->
    <div class="page-head">
      <div>
        <div class="page-title">数据建模与 ABox</div>
        <div class="page-desc">在一个入口完成「接入数据源 → AI 辅助建模生成 TBox → 字段映射/关系映射 → 同步任务生成 ABox」全流程；本体模型构建页专注管理对象、关系、规则与版本。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
        <button class="btn btn-sm btn-primary" @click="openDsModal()">＋ 新增数据源</button>
      </div>
    </div>

    <!-- TBox / ABox 操作引导：把「接数据源 → AI 辅助建模 TBox → 字段映射 → 同步 ABox」串联成四步 -->
    <div class="card mb14" style="box-shadow: none; background: linear-gradient(135deg, #fbfaff, #f6f3ff)">
      <div class="row-between wrap" style="margin-bottom: 10px">
        <div>
          <div class="bold" style="color: var(--text)">数据源 → TBox → ABox 操作流程</div>
          <div class="fs12 muted">先接入数据源，再到「AI 辅助建模」生成并发布 TBox，最后配置字段映射、关系映射并创建同步任务生成 ABox 实例与关系边。</div>
        </div>
        <button class="btn btn-sm btn-primary" @click="activeTab = 'ai'">② 去 AI 辅助建模 TBox →</button>
      </div>
      <div class="grid g4">
        <div :style="stepStyle(activeTab === 'ds')" @click="activeTab = 'ds'">
          <div class="fs12 muted">步骤 1</div>
          <div class="bold" style="color: var(--text)">接入数据源</div>
          <div class="fs12 muted">已接入 {{ datasources.length }} 个数据源</div>
        </div>
        <div :style="stepStyle(activeTab === 'ai')" @click="activeTab = 'ai'">
          <div class="fs12 muted">步骤 2</div>
          <div class="bold" style="color: var(--text)">AI 辅助建模（TBox）</div>
          <div class="fs12 muted">按业务描述或从数据源建模并发布版本</div>
        </div>
        <div :style="stepStyle(activeTab === 'map' || activeTab === 'rel')" @click="activeTab = 'map'">
          <div class="fs12 muted">步骤 3</div>
          <div class="bold" style="color: var(--text)">配置字段 / 关系映射</div>
          <div class="fs12 muted">字段 {{ mappings.length }} 条 · 关系 {{ relationMappings.length }} 条</div>
        </div>
        <div :style="stepStyle(activeTab === 'task')" @click="activeTab = 'task'">
          <div class="fs12 muted">步骤 4</div>
          <div class="bold" style="color: var(--text)">同步 ABox 实例</div>
          <div class="fs12 muted">已创建 {{ tasks.length }} 个同步任务</div>
        </div>
      </div>
    </div>

    <!-- 概览 KPI 区：数据源数（在线/异常）、字段映射数、同步任务数、最近同步成功率 -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">数据源</div>
        <div class="kpi-value num">{{ datasources.length }}<small>个</small></div>
        <div class="kpi-foot">在线 {{ onlineCount }} 个 · 异常 {{ datasources.length - onlineCount }} 个</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">字段映射</div>
        <div class="kpi-value num">{{ mappings.length }}<small>条</small></div>
        <div class="kpi-foot">源字段 → 本体对象属性</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">同步任务</div>
        <div class="kpi-value num">{{ tasks.length }}<small>个</small></div>
        <div class="kpi-foot">启用 {{ tasks.filter((t) => t.status === '启用').length }} 个</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">最近同步成功率</div>
        <div class="kpi-value num" style="color: var(--green)">{{ successRate }}<small>%</small></div>
        <div class="kpi-foot">最近结果成功 {{ tasks.filter((t) => t.lastResult === '成功').length }} 个</div>
      </div>
    </div>

    <!-- 主内容卡片：标签页切换数据源接入 / AI 辅助建模 / 字段映射 / 同步任务与日志 -->
    <div class="card flush">
      <div class="tabs" style="margin: 0; padding: 0 14px">
        <div class="tab" :class="{ active: activeTab === 'ds' }" @click="activeTab = 'ds'">数据源接入 <span class="muted">{{ datasources.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'ai' }" @click="activeTab = 'ai'">AI 辅助建模</div>
        <div class="tab" :class="{ active: activeTab === 'versions' }" @click="activeTab = 'versions'">版本管理</div>
        <div class="tab" :class="{ active: activeTab === 'map' }" @click="activeTab = 'map'">字段映射 <span class="muted">{{ mappings.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'rel' }" @click="activeTab = 'rel'">关系映射 <span class="muted">{{ relationMappings.length }}</span></div>
        <div class="tab" :class="{ active: activeTab === 'task' }" @click="activeTab = 'task'">同步任务与日志 <span class="muted">{{ tasks.length }}</span></div>
      </div>

      <div style="padding: 14px 16px">
        <!-- AI 辅助建模标签页：按业务描述建模 + 从数据源建模，生成 TBox 草稿后切到版本管理发布 -->
        <template v-if="activeTab === 'ai'">
          <AiModeling @saved="goVersions" />
        </template>

        <!-- 版本管理标签页：发布 TBox 版本、查看改动、回滚与新建版本 -->
        <template v-if="activeTab === 'versions'">
          <VersionManagement @go-map="goMap" />
        </template>

        <!-- 数据源接入标签页：数据源列表，支持测试连接（真实探测）、编辑、删除 -->
        <template v-if="activeTab === 'ds'">
          <SourceSettings v-if="auth.user?.roleCode === 'system' && !loading" />
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>数据源名称</th>
                  <th>类型</th>
                  <th>连接地址</th>
                  <th>账号</th>
                  <th>状态</th>
                  <th>最近同步</th>
                  <th>说明</th>
                  <th style="width: 210px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="d in datasources" :key="d.id">
                  <td class="bold" style="color: var(--text)">{{ d.name }}</td>
                  <td><span class="tag blue">{{ d.type }}</span></td>
                  <td class="mono fs12" style="max-width: 280px; word-break: break-all">{{ d.url || '—' }}</td>
                  <td>{{ d.user || '—' }}</td>
                  <td>
                    <span class="tag" :class="d.status === '在线' ? 'green' : 'red'">{{ d.status }}</span>
                  </td>
                  <td class="fs12">{{ d.lastSync || '尚未同步' }}</td>
                  <td style="max-width: 220px">{{ d.desc || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs btn-ghost" :disabled="testingId === d.id" @click="testDs(d)">{{ testingId === d.id ? '测试中...' : '测试连接' }}</button>
                      <button class="btn btn-xs" @click="openDsModal(d)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeDs(d)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!datasources.length">
                  <td colspan="8"><div class="empty">暂无数据源，点击右上角「新增数据源」接入</div></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="note">测试连接均为真实探测：MySQL/PostgreSQL 执行 JDBC 连接校验；TDengine 调用 REST SQL 接口；MQTT 执行 CONNECT/CONNACK 握手；MinIO 校验凭证并列出存储桶；REST API 执行 HTTP 请求；文件系统校验路径可读。</div>
        </template>

        <!-- 字段映射标签页：源字段 → 本体对象属性映射列表，支持新增、编辑、删除 -->
        <template v-if="activeTab === 'map'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">映射关系格式为 [{source: 源字段, target: 本体属性}]，目标对象必须存在于本体模型，否则无法保存。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openMapModal()">＋ 新增字段映射</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>映射名称</th>
                  <th>数据源</th>
                  <th>源表 / 主题</th>
                  <th>目标对象</th>
                  <th>字段映射</th>
                  <th>状态</th>
                  <th style="width: 150px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="m in mappings" :key="m.id">
                  <td class="bold" style="color: var(--text)">{{ m.name }}</td>
                  <td>{{ dsName(m.dsId) }}</td>
                  <td class="mono fs12">{{ m.table || '—' }}</td>
                  <td>
                    <span class="tag">{{ typeName(m.target) }}</span>
                    <span class="muted fs12" style="margin-left: 4px">{{ m.target }}</span>
                  </td>
                  <td style="max-width: 340px">
                    <div class="row wrap" style="gap: 5px">
                      <span v-for="(f, i) in m.mappings || []" :key="i" class="chip">
                        <span class="mono">{{ f.source }}</span> → <span class="mono">{{ f.target }}</span>
                      </span>
                    </div>
                  </td>
                  <td><span class="tag" :class="m.status === '启用' ? 'green' : 'gray'">{{ m.status }}</span></td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openMapModal(m)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeMap(m)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!mappings.length">
                  <td colspan="7"><div class="empty">暂无字段映射</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 关系映射标签页：把源表关联字段映射到 TBox 关系，同步时生成 ABox 实例关系边 -->
        <template v-if="activeTab === 'rel'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">关系映射用于把两张源表的关联字段（如 site.id = device.site_id）转换成本体关系边；同步任务需同时勾选两端字段映射才能生成关系。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openRelModal()">＋ 新增关系映射</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>映射名称</th>
                  <th>数据源</th>
                  <th>本体关系</th>
                  <th>起点映射.字段 → 终点映射.字段</th>
                  <th>状态</th>
                  <th>更新时间</th>
                  <th style="width: 150px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in relationMappings" :key="r.id">
                  <td class="bold" style="color: var(--text)">{{ r.name }}</td>
                  <td>{{ dsName(r.dsId) }}</td>
                  <td>
                    <span class="tag blue">{{ r.relationKey }}</span>
                    <span class="muted fs12" style="margin-left: 4px">{{ r.relationName || '' }}</span>
                    <div class="fs12 muted" v-if="r.relationSubjectType">要求 {{ typeName(r.relationSubjectType) }} → {{ typeName(r.relationObjectType) }}</div>
                  </td>
                  <td class="fs12">
                    <span class="mono">{{ r.subjectMappingName || ('映射 #' + r.subjectMappingId) }}</span>
                    <span class="muted">.</span>
                    <span class="mono">{{ r.subjectColumn }}</span>
                    <span class="muted"> → </span>
                    <span class="mono">{{ r.objectMappingName || ('映射 #' + r.objectMappingId) }}</span>
                    <span class="muted">.</span>
                    <span class="mono">{{ r.objectColumn }}</span>
                  </td>
                  <td><span class="tag" :class="r.status === '启用' ? 'green' : 'gray'">{{ r.status }}</span></td>
                  <td class="fs12">{{ r.updatedAt || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openRelModal(r)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeRel(r)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!relationMappings.length">
                  <td colspan="7"><div class="empty">暂无关系映射，点击右上角「新增关系映射」配置</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 同步任务标签页：同步任务列表，支持立即同步、查看同步日志、编辑、删除 -->
        <template v-if="activeTab === 'task'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">执行同步会真实读取数据源（JDBC / TDengine REST / REST API / MinIO / 文件系统）并按字段映射幂等写入 abox 图谱；同步任务可同时勾选多个字段映射，写入节点后按启用的关系映射生成关系边；上次同步生成但本次不再产生的旧节点与旧关系会被清理。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openTaskModal()">＋ 新增同步任务</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>任务名称</th>
                  <th>数据源</th>
                  <th>字段映射</th>
                  <th>来源 → 目标</th>
                  <th>频率</th>
                  <th>状态</th>
                  <th>最近执行</th>
                  <th>最近结果</th>
                  <th style="width: 230px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="t in tasks" :key="t.id">
                  <td class="bold" style="color: var(--text)">{{ t.name }}</td>
                  <td>{{ dsName(t.dsId) }}</td>
                  <td class="fs12">
                    <div class="row wrap" style="gap: 4px">
                      <span v-for="mid in taskMappingIds(t)" :key="mid" class="tag">{{ mapName(mid) }}</span>
                    </div>
                    <div v-if="relationsForTask(t).length" class="fs12 muted" style="margin-top: 4px">
                      自动生成关系：{{ relationsForTask(t).map((r) => r.relationKey).join('、') }}
                    </div>
                  </td>
                  <td class="fs12">{{ t.source || '—' }} <span class="muted">→</span> {{ t.target || '—' }}</td>
                  <td><span class="tag gray">{{ t.freq }}</span></td>
                  <td><span class="tag" :class="t.status === '启用' ? 'green' : 'gray'">{{ t.status }}</span></td>
                  <td class="fs12">{{ t.lastRun || '尚未执行' }}</td>
                  <td>
                    <span v-if="t.lastResult" class="tag" :class="t.lastResult === '成功' ? 'green' : 'red'">{{ t.lastResult }}</span>
                    <span v-else class="muted">—</span>
                  </td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs btn-primary" :disabled="runningId === t.id" @click="runTask(t)">{{ runningId === t.id ? '同步中...' : '立即同步' }}</button>
                      <button class="btn btn-xs btn-ghost" @click="openLogs(t)">日志</button>
                      <button class="btn btn-xs" @click="openTaskModal(t)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeTask(t)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!tasks.length">
                  <td colspan="9"><div class="empty">暂无同步任务</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </div>
    </div>

    <!-- 数据源新增/编辑弹窗：配置名称、类型、连接地址、账号密码与说明，提交调用 submitDs -->
    <Modal v-model="dsModal" :title="dsForm.id ? '编辑数据源' : '新增数据源'" width="wide">
      <div class="form-grid">
        <div class="field"><label>数据源名称 *</label><input v-model="dsForm.name" class="txt" /></div>
        <div class="field">
          <label>数据源类型</label>
          <select v-model="dsForm.type">
            <option>MySQL</option><option>PostgreSQL</option><option>TDengine</option><option>MQTT</option><option>MinIO</option><option>REST API</option><option>文件系统</option>
          </select>
        </div>
        <div class="field full">
          <label>连接地址 *</label>
          <input v-model="dsForm.url" class="txt mono" placeholder="jdbc:mysql://host:3306/db、http://host:6041（TDengine REST）、mqtt://host:1883、http://minio:9000、/data/ops 或 https://api..." />
          <div class="fs12 muted" style="margin-top: 4px">MySQL 填 jdbc:mysql://...；TDengine 填 REST 地址 http://host:6041；MQTT 填 mqtt://host:1883；MinIO 填 http://host:9000；文件系统填目录或文件绝对路径。</div>
        </div>
        <div class="field"><label>账号</label><input v-model="dsForm.user" class="txt" /></div>
        <div class="field"><label>密码 / 密钥</label><input v-model="dsForm.password" class="txt" type="password" placeholder="连接地址不变时，留空保留原密码" /></div>
        <div class="field full"><label>说明</label><input v-model="dsForm.desc" class="txt" /></div>
      </div>
      <template #footer>
        <button class="btn" @click="dsModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitDs">保存</button>
      </template>
    </Modal>

    <!-- 字段映射新增/编辑弹窗：绑定数据源与源表（选择数据源后自动加载表清单）、目标本体对象与字段映射行，提交调用 submitMap -->
    <Modal v-model="mapModal" :title="mapForm.id ? '编辑字段映射' : '新增字段映射'" width="wide">
      <div class="form-grid">
        <div class="field"><label>映射名称 *</label><input v-model="mapForm.name" class="txt" /></div>
        <div class="field">
          <label>数据源</label>
          <select v-model.number="mapForm.dsId" @change="onMapDsChange">
            <option :value="0">未绑定</option>
            <option v-for="d in datasources" :key="d.id" :value="d.id">{{ d.name }}</option>
          </select>
        </div>
        <div class="field">
          <label>源表 / 主题 / 文件</label>
          <input v-model="mapForm.table" class="txt mono" list="ds-table-options" placeholder="如 energy_device 或 bucket/object" />
          <datalist id="ds-table-options">
            <option v-for="t in dsTables" :key="t" :value="t" />
          </datalist>
          <div class="fs12 muted" style="margin-top: 4px">选择数据源后自动读取可用表/文件清单，也可手工输入；MinIO 填写 bucket/object。</div>
        </div>
        <div class="field">
          <label>目标对象类型 *</label>
          <select v-model="mapForm.target" @change="onMapTargetChange">
            <option value="">请选择</option>
            <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
          </select>
          <!-- 提示：选择目标对象后会自动带出该对象在本体中已定义的属性 -->
          <div class="fs12 muted" style="margin-top: 4px">选择目标对象类型后，自动带出该对象已定义的属性，只需填写对应的源字段。</div>
        </div>
        <div class="field"><label>状态</label><select v-model="mapForm.status"><option>启用</option><option>停用</option></select></div>
      </div>
      <div class="divider"></div>
      <div class="row-between mb12">
        <div class="row">
          <div class="bold">字段映射（{{ mapForm.mappings.length }}）</div>
          <!-- 已选择目标对象时展示带出的属性数量，便于确认预填结果 -->
          <span v-if="mapTargetAttrs.length" class="muted fs12">已带出对象属性 {{ mapTargetAttrs.length }} 个</span>
        </div>
        <button class="btn btn-sm btn-ghost" @click="mapForm.mappings.push({ source: '', target: '' })">＋ 添加映射</button>
      </div>
      <!-- 本体属性候选：展示当前目标对象已定义的属性标识，输入时可直接选择 -->
      <datalist id="map-attr-options">
        <option v-for="a in mapTargetAttrs" :key="a.key" :value="a.key">{{ a.name }}{{ a.type ? ' · ' + a.type : '' }}</option>
      </datalist>
      <div v-if="mapForm.mappings.length" class="table-wrap" style="border: 1px solid var(--line); border-radius: 8px">
        <table>
          <thead>
            <tr><th>源字段</th><th>本体属性</th><th style="width: 60px"></th></tr>
          </thead>
          <tbody>
            <tr v-for="(m, i) in mapForm.mappings" :key="i">
              <td><input v-model="m.source" class="txt input-sm w100 mono" placeholder="如 dev_code" /></td>
              <td>
                <!-- 本体属性：预填目标对象属性标识，同时展示中文名与数据类型，仍允许手动修改 -->
                <input v-model="m.target" class="txt input-sm w100 mono" list="map-attr-options" placeholder="如 code" />
                <div v-if="mapAttrMeta(m.target)" class="fs12 muted" style="margin-top: 4px">{{ mapAttrMeta(m.target) }}</div>
              </td>
              <td><button class="btn btn-xs btn-danger" @click="mapForm.mappings.splice(i, 1)">删</button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else class="empty" style="padding: 14px">暂无字段映射，点击「添加映射」</div>
      <template #footer>
        <button class="btn" @click="mapModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitMap">保存</button>
      </template>
    </Modal>

    <!-- 关系映射新增/编辑弹窗：选择本体关系及两端字段映射与关联字段，提交调用 submitRel -->
    <Modal v-model="relModal" :title="relForm.id ? '编辑关系映射' : '新增关系映射'" width="wide">
      <div class="form-grid">
        <div class="field"><label>映射名称</label><input v-model="relForm.name" class="txt" placeholder="留空自动生成" /></div>
        <div class="field">
          <label>数据源 *</label>
          <select v-model.number="relForm.dsId" @change="onRelDsChange">
            <option :value="0">请选择</option>
            <option v-for="d in datasources" :key="d.id" :value="d.id">{{ d.name }}</option>
          </select>
        </div>
        <div class="field">
          <label>本体关系 *</label>
          <select v-model="relForm.relationKey" @change="onRelRelationChange">
            <option value="">请选择</option>
            <option v-for="r in relations" :key="r.relationKey" :value="r.relationKey">
              {{ r.name }}（{{ r.relationKey }}）：{{ typeName(r.subject) }} → {{ typeName(r.object) }}
            </option>
          </select>
          <!-- 选择关系后明确展示要求的起点/终点对象类型，并说明下方映射已联动过滤 -->
          <div v-if="relRelation" class="fs12 muted" style="margin-top: 4px">
            要求起点：{{ typeName(relRelation.subject) }}，终点：{{ typeName(relRelation.object) }}；下方仅展示类型匹配的字段映射
          </div>
        </div>
        <div class="field"><label>状态</label><select v-model="relForm.status"><option>启用</option><option>停用</option></select></div>
        <div class="field">
          <label>起点字段映射 *</label>
          <select v-model.number="relForm.subjectMappingId" @change="loadRelColumns('subject')">
            <option :value="0">{{ relForm.relationKey ? (relSubjectOptions.length ? '请选择' : '暂无匹配的字段映射') : '请先选择本体关系' }}</option>
            <option v-for="m in relSubjectOptions" :key="m.id" :value="m.id">{{ m.name }}（{{ m.target }}）</option>
          </select>
        </div>
        <div class="field">
          <label>起点关联字段 *</label>
          <input v-model="relForm.subjectColumn" class="txt mono" list="rel-subject-columns" placeholder="如 id" />
          <datalist id="rel-subject-columns">
            <option v-for="c in relSubjectColumns" :key="c" :value="c" />
          </datalist>
        </div>
        <div class="field">
          <label>终点字段映射 *</label>
          <select v-model.number="relForm.objectMappingId" @change="loadRelColumns('object')">
            <option :value="0">{{ relForm.relationKey ? (relObjectOptions.length ? '请选择' : '暂无匹配的字段映射') : '请先选择本体关系' }}</option>
            <option v-for="m in relObjectOptions" :key="m.id" :value="m.id">{{ m.name }}（{{ m.target }}）</option>
          </select>
        </div>
        <div class="field">
          <label>终点关联字段 *</label>
          <input v-model="relForm.objectColumn" class="txt mono" list="rel-object-columns" placeholder="如 site_id" />
          <datalist id="rel-object-columns">
            <option v-for="c in relObjectColumns" :key="c" :value="c" />
          </datalist>
        </div>
      </div>
      <div class="note">
        生成规则：起点行[起点关联字段] = 终点行[终点关联字段]，匹配成功后生成「起点节点 — 本体关系 → 终点节点」的 ABox 关系边。<br />
        例如关系 Site hasDevice Device：起点选 Site 字段映射、起点字段填主键 id；终点选 Device 字段映射、终点字段填外键 site_id。
      </div>
      <template #footer>
        <button class="btn" @click="relModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitRel">保存</button>
      </template>
    </Modal>

    <!-- 同步任务新增/编辑弹窗：绑定数据源与字段映射，配置同步频率与启停状态，提交调用 submitTask -->
    <Modal v-model="taskModal" :title="taskForm.id ? '编辑同步任务' : '新增同步任务'" width="wide">
      <div class="form-grid">
        <div class="field"><label>任务名称 *</label><input v-model="taskForm.name" class="txt" /></div>
        <div class="field">
          <label>数据源</label>
          <select v-model.number="taskForm.dsId" @change="onTaskDsChange">
            <option :value="0">未绑定</option>
            <option v-for="d in datasources" :key="d.id" :value="d.id">{{ d.name }}</option>
          </select>
        </div>
        <div class="field full">
          <label>字段映射（可多选，至少选择一个）*</label>
          <div class="row wrap" style="gap: 8px">
            <label
              v-for="m in mappings"
              :key="m.id"
              class="chip"
              style="cursor: pointer; display: inline-flex; align-items: center; gap: 4px"
            >
              <input type="checkbox" :value="m.id" v-model="taskForm.mappingIds" />
              {{ m.name }}（{{ m.target }}）
            </label>
          </div>
          <div class="fs12 muted" style="margin-top: 4px">同步时先写入所选映射的实例节点，再按启用的关系映射自动生成关系边；关系两端所在映射需同时勾选。</div>
          <div v-if="taskFormRelations.length" class="fs12 muted" style="margin-top: 4px">
            将自动生成关系：{{ taskFormRelations.map((r) => r.relationKey).join('、') }}
          </div>
        </div>
        <div class="field">
          <label>同步频率</label>
          <select v-model="taskForm.freq">
            <option>实时</option><option>每 10 分钟</option><option>每小时</option><option>每日 02:00</option>
          </select>
        </div>
        <div class="field"><label>来源描述</label><input v-model="taskForm.source" class="txt" placeholder="如 运营主库" /></div>
        <div class="field"><label>目标描述</label><input v-model="taskForm.target" class="txt" placeholder="如 Site/Device" /></div>
        <div class="field"><label>状态</label><select v-model="taskForm.status"><option>启用</option><option>停用</option></select></div>
      </div>
      <template #footer>
        <button class="btn" @click="taskModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitTask">保存</button>
      </template>
    </Modal>

    <!-- 同步日志弹窗：展示指定同步任务最近 50 条执行记录（开始/结束时间、状态、记录数、说明） -->
    <Modal v-model="logsModal" :title="`同步日志 · ${logsTask?.name || ''}`" width="xwide">
      <div class="row mb12">
        <span class="tag gray">任务 ID {{ logsTask?.id }}</span>
        <span class="muted fs12">最多展示最近 50 条同步记录</span>
      </div>
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>开始时间</th>
              <th>结束时间</th>
              <th>状态</th>
              <th>记录数</th>
              <th>关系数</th>
              <th>说明</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="l in logs" :key="l.id">
              <td class="fs12 mono">{{ l.startedAt }}</td>
              <td class="fs12 mono">{{ l.finishedAt }}</td>
              <td><span class="tag" :class="l.status === '成功' ? 'green' : 'red'">{{ l.status }}</span></td>
              <td class="num">{{ l.records ?? 0 }}</td>
              <td class="num">{{ l.edges ?? 0 }}</td>
              <td>{{ l.message }}</td>
            </tr>
            <tr v-if="!logs.length">
              <td colspan="6"><div class="empty">暂无同步日志</div></td>
            </tr>
          </tbody>
        </table>
      </div>
      <template #footer>
        <button class="btn" @click="logsModal = false">关闭</button>
      </template>
    </Modal>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import SourceSettings from '../components/auto/SourceSettings.vue'
import AiModeling from '../components/auto/AiModeling.vue'
import VersionManagement from '../components/auto/VersionManagement.vue'
import { useAuthStore } from '../stores/auth'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from '../components/Modal.vue'
import { http } from '../utils/http'

/** 路由对象：支持通过 ?tab=ds|ai|map|task 直接定位对应页签 */
const route = useRoute()
const router = useRouter()
/** 页面数据加载中标记 */
const auth = useAuthStore()
const loading = ref(true)
/** 弹窗表单提交中标记 */
const busy = ref(false)
/** 当前激活标签页：ds（数据源接入）/ ai（AI 辅助建模）/ versions（版本管理）/ map（字段映射）/ task（同步任务与日志） */
const initialTab = String(route.query.tab || 'ds')
const activeTab = ref(['ds', 'ai', 'versions', 'map', 'rel', 'task'].includes(initialTab) ? initialTab : 'ds')
watch(() => route.query.tab, (tab) => {
  const value = String(tab || '')
  if (['ds', 'ai', 'versions', 'map', 'rel', 'task'].includes(value)) activeTab.value = value
})
/**
 * 从数据源建模审核加入草稿后切到本页「版本管理」发布 TBox，不再跳回本体模型构建页。
 */
async function goVersions() {
  activeTab.value = 'versions'
  await router.replace({ path: '/data-modeling', query: { tab: 'versions' } })
}
/** 版本发布后切到字段映射页签，继续配置 ABox 同步。 */
async function goMap() {
  activeTab.value = 'map'
  await router.replace({ path: '/data-modeling', query: { tab: 'map' } })
}

/**
 * 生成流程步骤卡片的内联样式：当前页签对应步骤高亮，其余步骤保持普通样式。
 * @param active 是否高亮当前步骤
 */
function stepStyle(active: boolean) {
  return {
    display: 'block',
    padding: '10px 12px',
    border: active ? '1px solid var(--primary)' : '1px solid var(--line)',
    borderRadius: '10px',
    background: active ? '#ffffff' : 'rgba(255,255,255,0.72)',
    cursor: 'pointer',
    textDecoration: 'none',
    color: 'inherit',
  }
}
/** 正在测试连接的数据源 ID（禁用对应按钮并显示测试中文案） */
const testingId = ref<number | null>(null)
/** 正在执行同步的任务 ID（禁用对应按钮并显示同步中文案） */
const runningId = ref<number | null>(null)

/** 数据源列表（GET /api/datasource/datasources） */
const datasources = ref<any[]>([])
/** 字段映射列表（GET /api/datasource/mappings） */
const mappings = ref<any[]>([])
/** 关系映射列表（GET /api/datasource/relation-mappings） */
const relationMappings = ref<any[]>([])
/** 同步任务列表（GET /api/datasource/sync-tasks） */
const tasks = ref<any[]>([])
/** 本体对象类型列表（GET /api/ontology/objects，用于映射目标对象选择与名称展示） */
const objects = ref<any[]>([])
/** 本体关系定义列表（GET /api/ontology/relations，用于关系映射选择） */
const relations = ref<any[]>([])

/** 状态为「在线」的数据源数量 */
const onlineCount = computed(() => datasources.value.filter((d) => d.status === '在线').length)
/** 最近同步成功率：有最近结果的同步任务中结果为「成功」的占比（百分比取整） */
const successRate = computed(() => {
  const done = tasks.value.filter((t) => t.lastResult)
  if (!done.length) return 0
  return Math.round((done.filter((t) => t.lastResult === '成功').length / done.length) * 100)
})

/**
 * 将本体对象编码转换为中文名称。
 * @param code 对象类型编码
 */
function typeName(code: string) {
  const o = objects.value.find((x) => x.code === code)
  return o ? o.cn : code || '—'
}
/**
 * 根据数据源 ID 获取数据源名称，未匹配时回退为「数据源 #id」，无 ID 显示「未绑定」。
 * @param id 数据源 ID
 */
function dsName(id: any) {
  const d = datasources.value.find((x) => x.id === Number(id))
  return d ? d.name : id ? `数据源 #${id}` : '未绑定'
}
/**
 * 根据映射 ID 获取字段映射名称，未匹配时回退为「映射 #id」，无 ID 显示「未绑定」。
 * @param id 字段映射 ID
 */
function mapName(id: any) {
  const m = mappings.value.find((x) => x.id === Number(id))
  return m ? m.name : id ? `映射 #${id}` : '未绑定'
}

/**
 * 加载数据源页面全部数据。
 * 并发请求数据源、字段映射、同步任务与本体对象四个接口，
 * 使用 Promise.allSettled 容错：成功项写入对应状态，任一失败时提示「部分数据源数据加载失败」。
 */
async function loadAll() {
  loading.value = true
  try {
    const res = await Promise.allSettled([
      http.get('/api/datasource/datasources'),
      http.get('/api/datasource/mappings'),
      http.get('/api/datasource/relation-mappings'),
      http.get('/api/datasource/sync-tasks'),
      http.get('/api/ontology/objects'),
      http.get('/api/ontology/relations'),
    ])
    const setters = [
      (v: any) => (datasources.value = v || []),
      (v: any) => (mappings.value = v || []),
      (v: any) => (relationMappings.value = v || []),
      (v: any) => (tasks.value = v || []),
      (v: any) => (objects.value = v || []),
      (v: any) => (relations.value = v || []),
    ]
    let failed = false
    res.forEach((r, i) => {
      if (r.status === 'fulfilled') setters[i](r.value)
      else failed = true
    })
    if (failed) ElMessage.error('部分数据源数据加载失败')
  } finally {
    loading.value = false
  }
}

// 数据源
/** 数据源弹窗显隐状态 */
const dsModal = ref(false)
/** 数据源表单：id=0 表示新增，非 0 表示编辑。 */
const dsForm = reactive<any>({ id: 0, name: '', type: 'MySQL', url: '', user: '', password: '', desc: '' })

/**
 * 打开数据源弹窗：传入数据源对象为编辑态并回填（密码始终清空），否则为新增态。
 * @param d 可选，待编辑的数据源
 */
function openDsModal(d?: any) {
  Object.assign(dsForm, { id: d?.id || 0, name: d?.name || '', type: d?.type || 'MySQL', url: d?.url || '', user: d?.user || '', password: '', desc: d?.desc || '' })
  dsModal.value = true
}

/**
 * 提交数据源表单。
 * 校验名称非空 → 按 id 新增（POST /api/datasource/datasources）或更新（PUT /api/datasource/datasources/:id）
 * → 成功后关闭弹窗并 loadAll 刷新。
 */
async function submitDs() {
  if (!dsForm.name.trim()) {
    ElMessage.warning('请填写数据源名称')
    return
  }
  busy.value = true
  try {
    const payload = { ...dsForm, name: dsForm.name.trim() }
    if (dsForm.id) await http.put(`/api/datasource/datasources/${dsForm.id}`, payload)
    else await http.post('/api/datasource/datasources', payload)
    ElMessage.success('数据源已保存')
    dsModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 测试数据源连接（后端真实探测：JDBC / TDengine REST / MQTT 握手 / MinIO / REST API / 文件路径）。
 * 调用 POST /api/datasource/datasources/:id/test：
 * - 返回 ok=true 提示成功与耗时；ok=false 警告失败原因与耗时；
 * - 请求完成后刷新数据源状态（loadAll）；finally 清除 testingId。
 * @param d 目标数据源
 */
async function testDs(d: any) {
  testingId.value = d.id
  try {
    const res = await http.post(`/api/datasource/datasources/${d.id}/test`, {})
    if (res?.ok) ElMessage.success(`${res.message}（耗时 ${res.latencyMs ?? 0} ms）`)
    else ElMessage.warning(`${res?.message || '连接测试失败'}（耗时 ${res?.latencyMs ?? 0} ms）`)
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '测试失败')
  } finally {
    testingId.value = null
  }
}

/**
 * 删除数据源：二次确认后调用 DELETE /api/datasource/datasources/:id（关联字段映射一并删除），
 * 成功后 loadAll 刷新。
 * @param d 目标数据源
 */
async function removeDs(d: any) {
  try {
    await ElMessageBox.confirm(`确认删除数据源「${d.name}」？其关联的字段映射将一并删除。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/datasource/datasources/${d.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 映射
/** 字段映射弹窗显隐状态 */
const mapModal = ref(false)
/** 当前数据源可用的表 / 主题 / 文件清单（供源表输入框 datalist 提示） */
const dsTables = ref<string[]>([])
/** 字段映射表单：dsId=0 未绑定，mappings 为 { source, target } 数组 */
const mapForm = reactive<any>({ id: 0, name: '', dsId: 0, table: '', target: '', status: '启用', mappings: [] as any[] })

/** 当前目标对象类型在本体中已定义的属性列表（由 /api/ontology/objects 的 attrs 字段提供） */
const mapTargetAttrs = computed<any[]>(() => {
  const obj = objects.value.find((o: any) => o.code === mapForm.target)
  return obj?.attrs || []
})

/**
 * 根据本体属性标识获取展示文案（中文名 · 数据类型）。
 * 用于在字段映射表格的本体属性列下方提示属性含义，未匹配到则返回空串。
 * @param key 本体属性标识（attrKey）
 */
function mapAttrMeta(key: string) {
  if (!key) return ''
  const attr = mapTargetAttrs.value.find((a: any) => a.key === key)
  if (!attr) return ''
  return [attr.name, attr.type].filter(Boolean).join(' · ')
}

/**
 * 按当前目标对象类型的属性重建字段映射行。
 * - 每个已定义属性生成一行，本体属性列预填 attrKey；
 * - 如果当前映射行已有相同 attrKey 的源字段，则保留已填写的源字段；
 * - keepExtra=true 时保留不属于该对象属性的已有映射行（编辑历史映射时使用）。
 */
function buildMappingsFromTarget(keepExtra = false) {
  const attrs = mapTargetAttrs.value
  const current = (mapForm.mappings || []).map((m: any) => ({
    source: m.source || '',
    target: m.target || '',
  }))
  if (!attrs.length) {
    // 未找到目标对象属性时保持原映射；若当前没有任何行则补一行空白映射便于手工输入
    if (!current.length) mapForm.mappings = [{ source: '', target: '' }]
    return
  }
  // 先记录已有映射中「目标属性 -> 源字段」的对应关系，避免重建时丢失用户已填写的源字段
  const sourceByTarget = new Map<string, string>()
  for (const m of current) {
    if (m.target && m.source) sourceByTarget.set(m.target, m.source)
  }
  // 按目标对象属性顺序生成映射行，确保每个已定义属性都显示出来
  const rows = attrs
    .filter((a: any) => a && a.key)
    .map((a: any) => ({ source: sourceByTarget.get(a.key) || '', target: a.key }))
  // 编辑历史映射时补充保留不在当前对象属性清单中的旧映射，避免保存时意外丢失
  if (keepExtra) {
    for (const m of current) {
      if (m.target && !rows.some((r) => r.target === m.target) && (m.source || m.target)) {
        rows.push(m)
      }
    }
  }
  // 极端情况下对象属性为空且无历史行时仍保留一行空映射
  if (!rows.length) rows.push({ source: '', target: '' })
  mapForm.mappings = rows
}

/**
 * 目标对象类型下拉变更：按新选择的已定义属性重建字段映射行，并尽量保留同属性已填写的源字段。
 */
function onMapTargetChange() {
  buildMappingsFromTarget(false)
}

/**
 * 加载指定数据源可用的表 / 主题 / 文件清单（GET /api/datasource/datasources/:id/tables）。
 * 无 dsId 或请求失败时置为空数组。
 * @param dsId 数据源 ID
 */
async function loadDsTables(dsId: number) {
  dsTables.value = []
  if (!dsId) return
  try {
    dsTables.value = (await http.get(`/api/datasource/datasources/${dsId}/tables`)) || []
  } catch {
    dsTables.value = []
  }
}

/**
 * 字段映射弹窗中数据源下拉变更：重新加载该数据源的表清单。
 */
function onMapDsChange() {
  loadDsTables(Number(mapForm.dsId) || 0)
}

/**
 * 打开字段映射弹窗。
 * 传入映射对象为编辑态并深拷贝 mappings 数组；否则为新增态，默认绑定首个数据源并预置一行空映射。
 * 打开后加载对应数据源的表清单。
 * @param m 可选，待编辑的字段映射
 */
function openMapModal(m?: any) {
  Object.assign(mapForm, {
    id: m?.id || 0,
    name: m?.name || '',
    dsId: m?.dsId ? Number(m.dsId) : datasources.value[0]?.id || 0,
    table: m?.table || '',
    target: m?.target || '',
    status: m?.status || '启用',
    mappings: (m?.mappings || []).map((x: any) => ({ source: x.source, target: x.target })),
  })
  if (!mapForm.mappings.length) mapForm.mappings.push({ source: '', target: '' })
  // 编辑已有映射或回填了目标对象时，把该对象已定义的属性一并带出并保留已填写的源字段
  if (mapForm.target) buildMappingsFromTarget(true)
  mapModal.value = true
  loadDsTables(Number(mapForm.dsId) || 0)
}

/**
 * 提交字段映射表单。
 * 依次校验：映射名称非空、目标对象类型已选、至少有一条非空字段映射（过滤 source/target 均为空的行）；
 * 按 id 新增（POST /api/datasource/mappings）或更新（PUT /api/datasource/mappings/:id）
 * → 成功后关闭弹窗并 loadAll 刷新。
 */
async function submitMap() {
  if (!mapForm.name.trim()) {
    ElMessage.warning('请填写映射名称')
    return
  }
  if (!mapForm.target) {
    ElMessage.warning('请选择目标对象类型')
    return
  }
  // 过滤掉源字段与本体属性均为空的行；仅保留 source/target 两个字段，避免把前端展示辅助字段写入映射配置
  const list = mapForm.mappings
    .map((m: any) => ({ source: (m.source || '').trim(), target: (m.target || '').trim() }))
    .filter((m: any) => m.source || m.target)
  if (!list.length) {
    ElMessage.warning('请至少配置一条字段映射')
    return
  }
  busy.value = true
  try {
    const payload = { ...mapForm, name: mapForm.name.trim(), mappings: list }
    if (mapForm.id) await http.put(`/api/datasource/mappings/${mapForm.id}`, payload)
    else await http.post('/api/datasource/mappings', payload)
    ElMessage.success('字段映射已保存')
    mapModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 删除字段映射：二次确认后调用 DELETE /api/datasource/mappings/:id，成功后 loadAll 刷新。
 * @param m 目标字段映射
 */
async function removeMap(m: any) {
  try {
    await ElMessageBox.confirm(`确认删除字段映射「${m.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/datasource/mappings/${m.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 关系映射
/** 关系映射弹窗显隐状态 */
const relModal = ref(false)
/** 关系映射表单：选择数据源、本体关系与两端字段映射及关联字段 */
const relForm = reactive<any>({
  id: 0,
  name: '',
  dsId: 0,
  relationKey: '',
  subjectMappingId: 0,
  subjectColumn: '',
  objectMappingId: 0,
  objectColumn: '',
  status: '启用',
})
/** 起点源表字段候选（用于关联字段 datalist 提示） */
const relSubjectColumns = ref<string[]>([])
/** 终点源表字段候选 */
const relObjectColumns = ref<string[]>([])
/** 当前关系映射弹窗所选数据源下的字段映射列表 */
const relDsMappings = computed(() => mappings.value.filter((m: any) => Number(m.dsId) === Number(relForm.dsId)))
/** 当前选中的本体关系定义（用于读取 subject/object 类型并联动过滤字段映射） */
const relRelation = computed(() => relations.value.find((r: any) => r.relationKey === relForm.relationKey) || null)

/**
 * 判断字段映射的目标对象类型是否兼容关系要求类型（精确匹配或通过父类型继承匹配）。
 * @param actual   字段映射的目标对象类型
 * @param expected 本体关系要求的起点/终点对象类型
 */
function isRelTypeCompatible(actual: string, expected: string): boolean {
  if (!actual || !expected) return false
  const seen = new Set<string>()
  let current = actual
  while (current && !seen.has(current)) {
    if (current === expected) return true
    seen.add(current)
    const obj = objects.value.find((o: any) => o.code === current)
    current = obj?.parent || obj?.parentCode || ''
  }
  return false
}

/** 起点字段映射候选：仅展示目标对象类型与关系 subject 兼容的映射 */
const relSubjectOptions = computed(() => {
  if (!relRelation.value) return []
  return relDsMappings.value.filter((m: any) => isRelTypeCompatible(m.target, relRelation.value.subject))
})

/** 终点字段映射候选：仅展示目标对象类型与关系 object 兼容的映射 */
const relObjectOptions = computed(() => {
  if (!relRelation.value) return []
  return relDsMappings.value.filter((m: any) => isRelTypeCompatible(m.target, relRelation.value.object))
})

/**
 * 关系或数据源变化后，检查已选起点/终点字段映射是否仍与关系要求类型兼容；
 * 不兼容时自动切换为当前候选中的第一个映射（没有候选则清空），并重新加载关联字段候选。
 */
function ensureRelMappingsCompatible() {
  if (!relRelation.value) return
  const subjectValid = relSubjectOptions.value.some((m: any) => Number(m.id) === Number(relForm.subjectMappingId))
  if (!subjectValid) {
    const next = relSubjectOptions.value[0]
    relForm.subjectMappingId = next ? Number(next.id) : 0
    relForm.subjectColumn = ''
    relSubjectColumns.value = []
    if (next) loadRelColumns('subject')
  }
  const objectValid = relObjectOptions.value.some((m: any) => Number(m.id) === Number(relForm.objectMappingId))
  if (!objectValid) {
    const next = relObjectOptions.value[0]
    relForm.objectMappingId = next ? Number(next.id) : 0
    relForm.objectColumn = ''
    relObjectColumns.value = []
    if (next) loadRelColumns('object')
  }
}

/**
 * 切换本体关系时，按关系的 subject/object 类型自动联动起点/终点字段映射与关联字段候选。
 */
function onRelRelationChange() {
  relForm.subjectMappingId = 0
  relForm.subjectColumn = ''
  relForm.objectMappingId = 0
  relForm.objectColumn = ''
  relSubjectColumns.value = []
  relObjectColumns.value = []
  ensureRelMappingsCompatible()
}

/**
 * 关系映射弹窗切换数据源时清空已选映射与关联字段，避免跨数据源残留；若已选关系则自动匹配新数据源下的映射。
 */
function onRelDsChange() {
  relForm.subjectMappingId = 0
  relForm.objectMappingId = 0
  relForm.subjectColumn = ''
  relForm.objectColumn = ''
  relSubjectColumns.value = []
  relObjectColumns.value = []
  ensureRelMappingsCompatible()
}

/**
 * 根据选中字段映射的源表读取字段名清单，作为关联字段输入框的候选下拉。
 * @param side subject（起点）或 object（终点）
 */
async function loadRelColumns(side: 'subject' | 'object') {
  const mid = side === 'subject' ? relForm.subjectMappingId : relForm.objectMappingId
  const mapping = mappings.value.find((m: any) => Number(m.id) === Number(mid))
  const targetRef = side === 'subject' ? relSubjectColumns : relObjectColumns
  targetRef.value = []
  if (!mapping || !mapping.dsId || !mapping.table) return
  try {
    const res = await http.get(
      `/api/datasource/datasources/${mapping.dsId}/preview?table=${encodeURIComponent(mapping.table)}&limit=1`,
    )
    targetRef.value = res?.columns || []
  } catch {
    targetRef.value = []
  }
}

/**
 * 打开关系映射弹窗：编辑态回填配置并按需加载两端字段清单，新增态默认选中首个数据源。
 * @param r 可选，待编辑的关系映射
 */
function openRelModal(r?: any) {
  Object.assign(relForm, {
    id: r?.id || 0,
    name: r?.name || '',
    dsId: r?.dsId ? Number(r.dsId) : datasources.value[0]?.id || 0,
    relationKey: r?.relationKey || '',
    subjectMappingId: r?.subjectMappingId ? Number(r.subjectMappingId) : 0,
    subjectColumn: r?.subjectColumn || '',
    objectMappingId: r?.objectMappingId ? Number(r.objectMappingId) : 0,
    objectColumn: r?.objectColumn || '',
    status: r?.status || '启用',
  })
  relSubjectColumns.value = []
  relObjectColumns.value = []
  relModal.value = true
  if (relForm.subjectMappingId) loadRelColumns('subject')
  if (relForm.objectMappingId) loadRelColumns('object')
}

/**
 * 提交关系映射表单：校验必填项后调用新增/更新接口，成功后刷新全部列表。
 */
async function submitRel() {
  if (!relForm.dsId) {
    ElMessage.warning('请选择数据源')
    return
  }
  if (!relForm.relationKey) {
    ElMessage.warning('请选择本体关系')
    return
  }
  if (!relForm.subjectMappingId || !relForm.subjectColumn.trim()) {
    ElMessage.warning('请选择起点字段映射并填写起点关联字段')
    return
  }
  if (!relForm.objectMappingId || !relForm.objectColumn.trim()) {
    ElMessage.warning('请选择终点字段映射并填写终点关联字段')
    return
  }
  busy.value = true
  try {
    const payload = {
      ...relForm,
      name: (relForm.name || '').trim(),
      subjectColumn: relForm.subjectColumn.trim(),
      objectColumn: relForm.objectColumn.trim(),
    }
    if (relForm.id) await http.put(`/api/datasource/relation-mappings/${relForm.id}`, payload)
    else await http.post('/api/datasource/relation-mappings', payload)
    ElMessage.success('关系映射已保存')
    relModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 删除关系映射：二次确认后调用 DELETE /api/datasource/relation-mappings/:id。
 * @param r 目标关系映射
 */
async function removeRel(r: any) {
  try {
    await ElMessageBox.confirm(`确认删除关系映射「${r.name}」？已生成的历史关系边将在关联同步任务下次执行时清理。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/datasource/relation-mappings/${r.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 同步任务
/** 同步任务弹窗显隐状态 */
const taskModal = ref(false)
/** 同步任务表单：dsId / mappingIds 支持一次绑定多个字段映射；mappingId 为兼容旧接口的首个映射 */
const taskForm = reactive<any>({ id: 0, name: '', dsId: 0, mappingId: 0, mappingIds: [] as number[], source: '', target: '', freq: '每 10 分钟', status: '启用' })

/**
 * 获取同步任务实际绑定的字段映射 ID 列表：优先 mappingIds，兼容旧任务单 mappingId。
 * @param t 同步任务
 */
function taskMappingIds(t: any): number[] {
  if (Array.isArray(t?.mappingIds) && t.mappingIds.length) return t.mappingIds.map((x: any) => Number(x))
  return t?.mappingId ? [Number(t.mappingId)] : []
}

/**
 * 计算同步任务会触发的启用关系映射：关系两端字段映射都在任务中且数据源一致。
 * @param t 同步任务
 */
function relationsForTask(t: any) {
  const ids = new Set(taskMappingIds(t))
  return relationMappings.value.filter(
    (r: any) =>
      r.status === '启用' &&
      ids.has(Number(r.subjectMappingId)) &&
      ids.has(Number(r.objectMappingId)) &&
      (!r.dsId || !t?.dsId || Number(r.dsId) === Number(t.dsId)),
  )
}

/** 当前同步任务表单将自动触发的关系映射（用于新建/编辑弹窗预览） */
const taskFormRelations = computed(() => {
  const ids = new Set((taskForm.mappingIds || []).map((x: any) => Number(x)))
  return relationMappings.value.filter(
    (r: any) =>
      r.status === '启用' &&
      ids.has(Number(r.subjectMappingId)) &&
      ids.has(Number(r.objectMappingId)) &&
      (!r.dsId || !taskForm.dsId || Number(r.dsId) === Number(taskForm.dsId)),
  )
})

/**
 * 同步任务弹窗切换数据源时，默认勾选该数据源下的首个字段映射。
 */
function onTaskDsChange() {
  const first = mappings.value.find((m: any) => Number(m.dsId) === Number(taskForm.dsId))
  taskForm.mappingIds = first ? [Number(first.id)] : []
}

/**
 * 打开同步任务弹窗。
 * 传入任务对象为编辑态并回填；否则为新增态，默认绑定首个数据源与其下首个字段映射。
 * @param t 可选，待编辑的同步任务
 */
function openTaskModal(t?: any) {
  const defaultDsId = t?.dsId ? Number(t.dsId) : datasources.value[0]?.id || 0
  const defaultIds = t ? taskMappingIds(t) : (mappings.value.find((m: any) => Number(m.dsId) === Number(defaultDsId))?.id
    ? [Number(mappings.value.find((m: any) => Number(m.dsId) === Number(defaultDsId)).id)]
    : [])
  Object.assign(taskForm, {
    id: t?.id || 0,
    name: t?.name || '',
    dsId: defaultDsId,
    mappingId: defaultIds[0] || 0,
    mappingIds: defaultIds,
    source: t?.source || '',
    target: t?.target || '',
    freq: t?.freq || '每 10 分钟',
    status: t?.status || '启用',
  })
  taskModal.value = true
}

/**
 * 提交同步任务表单。
 * 校验任务名称与至少一个字段映射 → 按 id 新增（POST /api/datasource/sync-tasks）或更新（PUT /api/datasource/sync-tasks/:id）
 * → 成功后关闭弹窗并 loadAll 刷新。
 */
async function submitTask() {
  if (!taskForm.name.trim()) {
    ElMessage.warning('请填写任务名称')
    return
  }
  const mappingIds = (taskForm.mappingIds || []).map((x: any) => Number(x)).filter((x: number) => x > 0)
  if (!mappingIds.length) {
    ElMessage.warning('请至少选择一个字段映射')
    return
  }
  busy.value = true
  try {
    const payload = { ...taskForm, name: taskForm.name.trim(), mappingId: mappingIds[0], mappingIds }
    if (taskForm.id) await http.put(`/api/datasource/sync-tasks/${taskForm.id}`, payload)
    else await http.post('/api/datasource/sync-tasks', payload)
    ElMessage.success('同步任务已保存')
    taskModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

/**
 * 删除同步任务：二次确认后调用 DELETE /api/datasource/sync-tasks/:id（同步日志一并删除），
 * 成功后 loadAll 刷新。
 * @param t 目标同步任务
 */
async function removeTask(t: any) {
  try {
    await ElMessageBox.confirm(`确认删除同步任务「${t.name}」？其同步日志将一并删除。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/datasource/sync-tasks/${t.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

/**
 * 立即执行同步任务（异步）。
 * 调用 POST /api/datasource/sync-tasks/:id/run，后端立即返回「运行中」并在后台线程执行：
 * - 收到响应后提示「同步已开始执行」，并轮询 GET /api/datasource/sync-tasks/:id/run-status 直到 running=false；
 * - 结束后按最近一次日志状态弹出成功/失败提示，并刷新任务列表与日志弹窗；
 * - 后端对同一任务做了互斥，重复点击会返回「正在执行中」错误；
 * - 请求异常时提示失败并仍刷新数据；finally 清除 runningId 解除按钮禁用。
 * @param t 目标同步任务
 */
async function runTask(t: any) {
  runningId.value = t.id
  try {
    const res = await http.post(`/api/datasource/sync-tasks/${t.id}/run`, {})
    ElMessage.info(res?.message || '同步已开始执行，完成后会自动提示')
    await loadAll()
    // 轮询执行状态：每 2 秒问一次，最多等 10 分钟（正常几百行约 50 秒内完成）
    const deadline = Date.now() + 10 * 60 * 1000
    let finalStatus: any = null
    while (Date.now() < deadline) {
      await new Promise((resolve) => setTimeout(resolve, 2000))
      const st = await http.get(`/api/datasource/sync-tasks/${t.id}/run-status`)
      if (!st?.running) {
        finalStatus = st
        break
      }
    }
    if (!finalStatus) {
      ElMessage.warning('同步仍在执行，请稍后到「日志」查看结果')
    } else if (finalStatus.status === '成功') {
      ElMessage.success(finalStatus.message || `同步完成，写入 ${finalStatus.records ?? 0} 条记录`)
    } else {
      ElMessage.warning(finalStatus.message || '同步失败')
    }
    await loadAll()
    if (logsModal.value && logsTask.value?.id === t.id) await loadLogs(t)
  } catch (e: any) {
    ElMessage.error(e?.message || '同步执行失败')
    await loadAll()
  } finally {
    runningId.value = null
  }
}

// 日志
/** 同步日志弹窗显隐状态 */
const logsModal = ref(false)
/** 当前查看日志的同步任务 */
const logsTask = ref<any>(null)
/** 同步日志列表 */
const logs = ref<any[]>([])

/**
 * 加载指定同步任务的执行日志（GET /api/datasource/sync-tasks/:id/logs，最多最近 50 条）。
 * @param t 同步任务
 */
async function loadLogs(t: any) {
  logs.value = (await http.get(`/api/datasource/sync-tasks/${t.id}/logs`)) || []
}

/**
 * 打开同步日志弹窗：记录目标任务、清空旧日志、打开弹窗并加载日志；失败时提示「日志加载失败」。
 * @param t 同步任务
 */
async function openLogs(t: any) {
  logsTask.value = t
  logs.value = []
  logsModal.value = true
  try {
    await loadLogs(t)
  } catch (e: any) {
    ElMessage.error(e?.message || '日志加载失败')
  }
}

// 页面挂载后加载数据源、映射、任务与本体对象
onMounted(loadAll)
</script>
