<template>
  <div class="page modeling-page" :class="{compact: autoEnabled && activeTab === 'ai'}">
    <!-- 页面头部：标题说明 + 刷新全部本体数据 -->
    <div class="page-head">
      <div>
        <div class="page-title">本体模型构建</div>
        <div class="page-desc">面向能源运营业务构建统一语义模型：对象类型、对象关系、约束规则、业务数据类型、术语枚举与版本发布，发布后写入 Fuseki Schema 命名图。</div>
      </div>
      <div class="page-actions">
        <button class="btn btn-sm" :disabled="loading" @click="loadAll">{{ loading ? '刷新中...' : '刷新' }}</button>
      </div>
    </div>

    <!-- 顶部 KPI 概览：对象类型数、对象关系数、约束规则数、语义资产数（数据类型/术语/枚举） -->
    <div class="grid g4 mb14">
      <div class="kpi">
        <div class="kpi-label">对象类型</div>
        <div class="kpi-value num">{{ overview?.objectTypes ?? '—' }}<small>类</small></div>
        <div class="kpi-foot">含继承层级的能源业务对象</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">对象关系</div>
        <div class="kpi-value num">{{ overview?.relations ?? '—' }}<small>条</small></div>
        <div class="kpi-foot">挂载 / 特化 / 组织 / 服务等</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">约束规则</div>
        <div class="kpi-value num">{{ overview?.rules ?? '—' }}<small>条</small></div>
        <div class="kpi-foot">模型公理与属性约束</div>
      </div>
      <div class="kpi">
        <div class="kpi-label">语义资产</div>
        <div class="kpi-value num">{{ overview?.semanticAssets ?? '—' }}<small>项</small></div>
        <div class="kpi-foot">数据类型 {{ overview?.dtypes ?? 0 }} · 术语 {{ overview?.terms ?? 0 }} · 枚举 {{ overview?.enums ?? 0 }}</div>
      </div>
    </div>

    <!-- 主内容卡片：多页签切换（对象类型 / 对象关系 / 约束规则 / 业务数据类型 / 术语与枚举 / 版本管理 / AI 辅助建模） -->
    <div class="card flush">
      <div class="tabs" style="margin: 0; padding: 0 14px">
        <div v-for="t in tabs" :key="t.key" class="tab" :class="{ active: activeTab === t.key }" @click="activeTab = t.key">
          {{ t.label }}
          <span v-if="t.count !== undefined" class="muted" style="margin-left: 4px">{{ t.count }}</span>
        </div>
      </div>
      <div style="padding: 14px 16px">
        <!-- 对象类型：支持按名称/标识/父类搜索与状态筛选，展示属性数量及前 3 个属性名，支持新增/编辑/删除 -->
        <template v-if="activeTab === 'objects'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <input v-model="objectKeyword" class="txt w220" placeholder="搜索对象名称 / 标识 / 父类" />
            <select v-model="objectStatusFilter" style="width: 130px">
              <option value="">全部状态</option>
              <option value="已发布">已发布</option>
              <option value="草稿">草稿</option>
            </select>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openObjectModal()">＋ 新增对象类型</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>中文名称</th>
                  <th>对象标识</th>
                  <th>父类</th>
                  <th>属性</th>
                  <th>实例数</th>
                  <th>来源</th>
                  <th>状态</th>
                  <th>业务术语</th>
                  <th>说明</th>
                  <th style="width: 210px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="o in filteredObjects" :key="o.code">
                  <td><span class="bold" style="color: var(--text)">{{ o.cn }}</span></td>
                  <td class="mono">{{ o.code }}</td>
                  <td>{{ o.parent || '—' }}</td>
                  <td>
                    <span class="tag blue">{{ o.attrs?.length || 0 }} 个属性</span>
                    <div v-if="o.attrs?.length" class="fs12 muted mt8" style="max-width: 230px; line-height: 1.7">
                      {{ o.attrs.slice(0, 3).map((a: any) => a.name).join('、') }}<span v-if="o.attrs.length > 3"> 等</span>
                    </div>
                  </td>
                  <td>
                    <div><span class="tag">{{ o.instanceCount ?? 0 }} 个实例</span></div>
                    <router-link class="fs12" :to="{ path: '/datasource', query: { tab: 'map' } }">去配置 ABox →</router-link>
                  </td>
                  <td>{{ o.source || '—' }}</td>
                  <td><span class="tag" :class="o.status === '已发布' ? 'green' : 'yellow'">{{ o.status }}</span></td>
                  <td>{{ o.term || '—' }}</td>
                  <td style="max-width: 220px">{{ o.desc || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openObjectModal(o)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeObject(o)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!filteredObjects.length">
                  <td colspan="10"><div class="empty">暂无匹配的对象类型</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 对象关系：展示定义域/值域、基数、反向关系与建模目标，支持关键字过滤与新增/编辑/删除 -->
        <template v-if="activeTab === 'relations'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <input v-model="relationKeyword" class="txt w220" placeholder="搜索关系名称 / 标识 / 对象" />
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openRelationModal()">＋ 新增对象关系</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>关系名称</th>
                  <th>关系标识</th>
                  <th>起点类型（定义域）</th>
                  <th></th>
                  <th>终点类型（值域）</th>
                  <th>基数</th>
                  <th>反向关系</th>
                  <th>建模目标</th>
                  <th>状态</th>
                  <th style="width: 160px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in filteredRelations" :key="r.relationKey">
                  <td class="bold" style="color: var(--text)">{{ r.name }}</td>
                  <td class="mono fs12">{{ r.relationKey }}</td>
                  <td>{{ typeName(r.subject) }} <span class="muted mono fs12">{{ r.subject }}</span></td>
                  <td class="muted">→</td>
                  <td>{{ typeName(r.object) }} <span class="muted mono fs12">{{ r.object }}</span></td>
                  <td><span class="tag">{{ r.card }}</span></td>
                  <td>
                    <template v-if="r.reversible"><span class="tag green">可逆</span> {{ r.rev }}</template>
                    <span v-else class="muted">否</span>
                  </td>
                  <td>{{ r.target || '—' }}</td>
                  <td><span class="tag green">{{ r.status || '已发布' }}</span></td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openRelationModal(r)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeRelation(r)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!filteredRelations.length">
                  <td colspan="10"><div class="empty">暂无匹配的对象关系</div></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="note">关系写入图谱前会依据「起点类型 / 终点类型」校验定义域与值域，并沿对象父类链支持子类型兼容。</div>
        </template>

        <!-- 约束规则：模型公理/属性约束/关系约束列表，展示级别与启停状态，支持编辑/删除 -->
        <template v-if="activeTab === 'rules'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">规则覆盖模型公理、属性约束与关系约束，质量中心会据此执行一致性检查。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openRuleModal()">＋ 新增约束规则</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>规则名称</th>
                  <th>规则类型</th>
                  <th>规则表达式</th>
                  <th>级别</th>
                  <th>启用</th>
                  <th>说明</th>
                  <th style="width: 160px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="r in rules" :key="r.id">
                  <td class="bold" style="color: var(--text)">{{ r.name }}</td>
                  <td><span class="tag">{{ r.type }}</span></td>
                  <td class="mono fs12" style="max-width: 320px; word-break: break-all">{{ r.expr }}</td>
                  <td>
                    <span class="tag" :class="r.level === 'error' ? 'red' : r.level === 'warn' ? 'yellow' : 'gray'">
                      {{ r.level === 'error' ? '错误' : r.level === 'warn' ? '警告' : '提示' }}
                    </span>
                  </td>
                  <td>
                    <button class="btn btn-xs" :class="r.on ? 'btn-green' : ''" @click="toggleRule(r)">{{ r.on ? '已启用' : '已停用' }}</button>
                  </td>
                  <td style="max-width: 240px">{{ r.desc || '—' }}</td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openRuleModal(r)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeRule(r)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!rules.length">
                  <td colspan="7"><div class="empty">暂无约束规则</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 业务数据类型：展示编码、基础类型、精度/范围/长度、校验规则、被属性引用数与状态 -->
        <template v-if="activeTab === 'dtypes'">
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">统一管理业务数据类型的精度、范围、长度与格式校验配置，被属性引用后不可删除。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openDtypeModal()">＋ 新增业务数据类型</button>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>编码</th>
                  <th>业务数据名称</th>
                  <th>基础类型</th>
                  <th>单位</th>
                  <th>精度 / 范围</th>
                  <th>校验规则</th>
                  <th>引用</th>
                  <th>状态</th>
                  <th style="width: 160px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="d in dtypes" :key="d.id">
                  <td class="mono fs12">{{ d.code }}</td>
                  <td class="bold" style="color: var(--text)">{{ d.name }}</td>
                  <td><span class="tag blue">{{ d.base }}</span></td>
                  <td>{{ d.unit || '—' }}</td>
                  <td class="fs12">
                    <template v-if="d.totalDigits || d.precision">总精度 {{ d.totalDigits || '—' }} / 小数位 {{ d.precision || '—' }}<br /></template>
                    <template v-if="d.min || d.max">范围 {{ d.min || '-∞' }} ~ {{ d.max || '+∞' }}<br /></template>
                    <template v-if="d.minLen || d.maxLen">长度 {{ d.minLen || 0 }} ~ {{ d.maxLen || '∞' }}</template>
                    <span v-if="!d.totalDigits && !d.precision && !d.min && !d.max && !d.minLen && !d.maxLen">—</span>
                  </td>
                  <td class="fs12">
                    <span class="tag gray">{{ d.format || '无校验' }}</span>
                    <span v-if="d.regex" class="mono" style="margin-left: 4px">{{ d.regex }}</span>
                    <span v-if="d.dateFormat" class="muted" style="margin-left: 4px">{{ d.dateFormat }}</span>
                    <span v-if="d.enumType" class="muted" style="margin-left: 4px">枚举：{{ d.enumType }}</span>
                  </td>
                  <td><span class="tag" :class="d.refCount > 0 ? 'blue' : 'gray'">{{ d.refCount }} 个属性</span></td>
                  <td><span class="tag" :class="d.status === '启用' ? 'green' : 'gray'">{{ d.status }}</span></td>
                  <td>
                    <div class="actions">
                      <button class="btn btn-xs" @click="openDtypeModal(d)">编辑</button>
                      <button class="btn btn-xs btn-danger" @click="removeDtype(d)">删除</button>
                    </div>
                  </td>
                </tr>
                <tr v-if="!dtypes.length">
                  <td colspan="9"><div class="empty">暂无业务数据类型</div></td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>

        <!-- 术语与枚举：左右双栏分别管理业务术语表（定义/同义词/关联对象）与枚举值域 -->
        <template v-if="activeTab === 'terms'">
          <div class="grid g2">
            <div>
              <div class="row-between mb12">
                <div class="bold">业务术语表</div>
                <button class="btn btn-sm btn-primary" @click="openTermModal()">＋ 新增术语</button>
              </div>
              <div class="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>术语</th>
                      <th>定义</th>
                      <th>同义词</th>
                      <th>关联对象</th>
                      <th style="width: 110px">操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="t in terms" :key="t.id">
                      <td class="bold" style="color: var(--text)">{{ t.name }}</td>
                      <td style="max-width: 260px">{{ t.def }}</td>
                      <td>{{ t.syn || '—' }}</td>
                      <td>{{ t.obj || '—' }}</td>
                      <td>
                        <div class="actions">
                          <button class="btn btn-xs" @click="openTermModal(t)">编辑</button>
                          <button class="btn btn-xs btn-danger" @click="removeTerm(t)">删除</button>
                        </div>
                      </td>
                    </tr>
                    <tr v-if="!terms.length">
                      <td colspan="5"><div class="empty">暂无术语</div></td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
            <div>
              <div class="row-between mb12">
                <div class="bold">枚举值域</div>
                <button class="btn btn-sm btn-primary" @click="openEnumModal()">＋ 新增枚举</button>
              </div>
              <div class="table-wrap">
                <table>
                  <thead>
                    <tr>
                      <th>枚举名称</th>
                      <th>枚举值</th>
                      <th>说明</th>
                      <th style="width: 110px">操作</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="e in enums" :key="e.id">
                      <td class="bold" style="color: var(--text)">{{ e.name }}</td>
                      <td>
                        <div class="row wrap">
                          <span v-for="v in e.items" :key="v" class="tag blue">{{ v }}</span>
                        </div>
                      </td>
                      <td>{{ e.description || '—' }}</td>
                      <td>
                        <div class="actions">
                          <button class="btn btn-xs" @click="openEnumModal(e)">编辑</button>
                          <button class="btn btn-xs btn-danger" @click="removeEnum(e)">删除</button>
                        </div>
                      </td>
                    </tr>
                    <tr v-if="!enums.length">
                      <td colspan="4"><div class="empty">暂无枚举</div></td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
          </div>
        </template>

        <!-- 版本管理：新建版本、发布（生成模型快照并写入 Fuseki Schema 命名图）、回滚（恢复快照并重写 Schema） -->
        <template v-if="activeTab === 'versions'">
          <div class="ao">
            <p v-if="publishError" role="alert">{{ publishError }}</p>
            <p v-for="v in versions.filter(v => v.canRecover)" :key="v.id" role="alert">版本 {{ v.version }} 的{{ v.recoveryAction === 'rollback' ? '回滚' : '发布' }}尚未完成，请重试以恢复。</p>
          </div>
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
          <div class="filter-bar" style="margin-bottom: 12px">
            <span class="muted fs12">发布版本会生成完整模型快照并写入 Fuseki schema 与 urn:ontology:schema_v{version} 命名图；回滚会恢复快照并重写 Schema。</span>
            <span style="flex: 1"></span>
            <button class="btn btn-sm btn-primary" @click="openVersionModal">＋ 新建版本</button>
          </div>
          <!-- 发布后引导：TBox 发布完成后，提示去数据源页配置字段映射并同步 ABox 实例 -->
          <div class="row-between wrap" style="margin-bottom: 12px; padding: 10px 12px; border: 1px solid var(--line); border-radius: 10px; background: #fbfaff">
            <span class="fs13">
              <template v-if="lastPublished">版本 {{ lastPublished }} 已发布，</template>
              <template v-else>TBox 发布后，</template>
              到「数据源配置与接入」配置字段映射并同步 ABox 实例。
            </span>
            <router-link class="btn btn-sm btn-primary" :to="{ path: '/datasource', query: { tab: 'map' } }">去配置字段映射并同步 ABox →</router-link>
          </div>
          <div class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>版本号</th>
                  <th>状态</th>
                  <th>当前版本</th>
                  <th>发布日期</th>
                  <th>操作人</th>
                  <th>更新说明</th>
                  <th style="width: 210px">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="v in versions" :key="v.id">
                  <td class="bold" style="color: var(--text)">{{ v.version }}</td>
                  <td><span class="tag" :class="v.status === '已发布' ? 'green' : 'yellow'">{{ v.status }}</span></td>
                  <td>
                    <span v-if="v.is_current" class="tag">当前</span>
                    <span v-else class="muted">—</span>
                  </td>
                  <td>{{ v.release_date || '—' }}</td>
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
                  <td colspan="7"><div class="empty">暂无版本记录</div></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="note">命名图约定：urn:ontology:schema 保存当前 Schema，urn:ontology:schema_v{version} 保存历史版本快照，urn:ontology:abox:{tenant} 保存租户实例数据。</div>
        </template>

        <PvM1Preview v-if="legacyEnabled && activeTab === 'pv-m1'" />
        <div v-if="autoEnabled && activeTab === 'ai'" class="grid g2 mb14 ao" role="group" aria-label="建模方式">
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
        <div v-if="autoEnabled && sourceOpened" v-show="activeTab === 'ai' && bySource">
          <SourceModel :key="reviewSequence" :rematch-id="rematchId" :objects="objects" :relations="relations" :versions="versions" @saved="showVersions" />
        </div>

        <!-- AI 辅助建模：左侧输入业务描述由 LLM 生成建议，右侧预览建议对象/关系/规则并支持一键应用 -->
        <template v-if="activeTab === 'ai' && (!autoEnabled || !bySource)">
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
    </div>

    <!-- 对象弹窗：编辑对象类型基础信息（标识、中文名、父类、来源、状态、术语、说明）及其属性列表（基础类型/必填/基数/业务数据类型/约束表达式） -->
    <Modal v-model="objectModal" :title="objectForm.editing ? '编辑对象类型' : '新增对象类型'" width="xwide">
      <div class="form-grid">
        <div class="field">
          <label>对象标识（英文，唯一）*</label>
          <input v-model="objectForm.code" class="txt mono" :disabled="objectForm.editing" placeholder="如 BatteryPack" />
        </div>
        <div class="field">
          <label>中文名称 *</label>
          <input v-model="objectForm.name" class="txt" placeholder="如 电池包" />
        </div>
        <div class="field">
          <label>父类</label>
          <input v-model="objectForm.parent" class="txt" list="parent-options" placeholder="物理对象 / 业务对象" />
          <datalist id="parent-options">
            <option value="物理对象"></option>
            <option value="业务对象"></option>
            <option v-for="o in objects" :key="o.code" :value="o.cn"></option>
          </datalist>
        </div>
        <div class="field">
          <label>来源</label>
          <select v-model="objectForm.source">
            <option value="本体建模">本体建模</option>
            <option value="AI 辅助建模">AI 辅助建模</option>
            <option value="模板导入">模板导入</option>
            <option value="业务沉淀">业务沉淀</option>
          </select>
        </div>
        <div class="field">
          <label>状态</label>
          <select v-model="objectForm.status">
            <option value="草稿">草稿</option>
            <option value="已发布">已发布</option>
          </select>
        </div>
        <div class="field">
          <label>业务术语</label>
          <input v-model="objectForm.term" class="txt" placeholder="关联业务术语" />
        </div>
        <div class="field full">
          <label>说明</label>
          <input v-model="objectForm.desc" class="txt" placeholder="对象业务含义与边界" />
        </div>
      </div>
      <div class="divider"></div>
      <div class="row-between mb12">
        <div class="bold">对象属性（{{ objectForm.attributes.length }}）</div>
        <button class="btn btn-sm btn-ghost" @click="addAttrRow">＋ 添加属性</button>
      </div>
      <div v-if="objectForm.attributes.length" class="table-wrap" style="border: 1px solid var(--line); border-radius: 8px">
        <table>
          <thead>
            <tr>
              <th style="min-width: 110px">属性标识</th>
              <th style="min-width: 110px">属性名称</th>
              <th style="min-width: 95px">基础类型</th>
              <th style="min-width: 80px">必填</th>
              <th style="min-width: 80px">基数</th>
              <th style="min-width: 120px">业务数据类型</th>
              <th style="min-width: 130px">约束表达式</th>
              <th style="min-width: 140px">说明</th>
              <th style="width: 50px"></th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(a, idx) in objectForm.attributes" :key="idx">
              <td><input v-model="a.key" class="txt input-sm w100 mono" placeholder="attrKey" /></td>
              <td><input v-model="a.name" class="txt input-sm w100" placeholder="属性名称" /></td>
              <td>
                <select v-model="a.type" class="input-sm w100">
                  <option v-for="t in baseTypes" :key="t" :value="t">{{ t }}</option>
                </select>
              </td>
              <td>
                <select v-model="a.req" class="input-sm w100">
                  <option value="是">是</option>
                  <option value="否">否</option>
                </select>
              </td>
              <td>
                <select v-model="a.card" class="input-sm w100">
                  <option value="1:1">1:1</option>
                  <option value="1:N">1:N</option>
                </select>
              </td>
              <td>
                <select v-model="a.dt" class="input-sm w100">
                  <option value="">—</option>
                  <option v-for="d in dtypes" :key="d.id" :value="d.name">{{ d.name }}</option>
                </select>
              </td>
              <td><input v-model="a.rule" class="txt input-sm w100 mono" placeholder="如 range(0,100)" /></td>
              <td><input v-model="a.desc" class="txt input-sm w100" placeholder="属性说明" /></td>
              <td><button class="btn btn-xs btn-danger" @click="objectForm.attributes.splice(idx, 1)">删</button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else class="empty" style="padding: 16px">暂无属性，点击「添加属性」定义对象字段</div>
      <template #footer>
        <button class="btn" @click="objectModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitObject">{{ busy ? '保存中...' : '保存对象' }}</button>
      </template>
    </Modal>

    <!-- 关系弹窗：编辑关系名称、标识、定义域/值域、基数、建模目标、可逆及反向关系名称、状态 -->
    <Modal v-model="relationModal" :title="relationForm.editing ? '编辑对象关系' : '新增对象关系'" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>关系名称 *</label>
          <input v-model="relationForm.name" class="txt" placeholder="如 包含" />
        </div>
        <div class="field">
          <label>关系标识（英文，唯一）</label>
          <input v-model="relationForm.relationKey" class="txt mono" :disabled="relationForm.editing" placeholder="留空自动生成 rel_xxx" />
        </div>
        <div class="field">
          <label>起点类型（定义域）*</label>
          <select v-model="relationForm.subject">
            <option value="">请选择</option>
            <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
          </select>
        </div>
        <div class="field">
          <label>终点类型（值域）*</label>
          <select v-model="relationForm.object">
            <option value="">请选择</option>
            <option v-for="o in objects" :key="o.code" :value="o.code">{{ o.cn }}（{{ o.code }}）</option>
          </select>
        </div>
        <div class="field">
          <label>基数</label>
          <select v-model="relationForm.card">
            <option value="1:1">1:1</option>
            <option value="1:N">1:N</option>
            <option value="N:1">N:1</option>
            <option value="N:M">N:M</option>
          </select>
        </div>
        <div class="field">
          <label>建模目标</label>
          <select v-model="relationForm.target">
            <option value="默认建模目标">默认建模目标</option>
            <option value="应用建模目标">应用建模目标</option>
            <option value="图谱推理目标">图谱推理目标</option>
          </select>
        </div>
        <div class="field">
          <label>是否可逆</label>
          <label class="row" style="height: 32px"><input v-model="relationForm.reversible" type="checkbox" class="checkbox" /> 可逆关系</label>
        </div>
        <div class="field">
          <label>反向关系名称 {{ relationForm.reversible ? '*' : '' }}</label>
          <input v-model="relationForm.rev" class="txt" :disabled="!relationForm.reversible" placeholder="如 被包含" />
        </div>
        <div class="field">
          <label>状态</label>
          <select v-model="relationForm.status">
            <option value="已发布">已发布</option>
            <option value="草稿">草稿</option>
          </select>
        </div>
        <div class="field full">
          <label>说明</label>
          <input v-model="relationForm.desc" class="txt" placeholder="关系语义说明" />
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="relationModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitRelation">{{ busy ? '保存中...' : '保存关系' }}</button>
      </template>
    </Modal>

    <!-- 规则弹窗：编辑规则名称、类型、表达式、级别、公理类型、定义域/值域、条件表达式、组合方式与启用状态 -->
    <Modal v-model="ruleModal" :title="ruleForm.id ? '编辑约束规则' : '新增约束规则'" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>规则名称 *</label>
          <input v-model="ruleForm.name" class="txt" placeholder="规则名称" />
        </div>
        <div class="field">
          <label>规则类型</label>
          <select v-model="ruleForm.type">
            <option value="模型公理">模型公理</option>
            <option value="属性约束">属性约束</option>
            <option value="关系约束">关系约束</option>
            <option value="业务规则">业务规则</option>
          </select>
        </div>
        <div class="field full">
          <label>规则表达式 *</label>
          <input v-model="ruleForm.expr" class="txt mono" placeholder="如 range(0,100) / unique / Site.mount Device" />
        </div>
        <div class="field">
          <label>级别</label>
          <select v-model="ruleForm.level">
            <option value="error">error（错误）</option>
            <option value="warn">warn（警告）</option>
            <option value="info">info（提示）</option>
          </select>
        </div>
        <div class="field">
          <label>公理类型</label>
          <select v-model="ruleForm.axType">
            <option value="">—</option>
            <option value="定义域/值域">定义域/值域</option>
            <option value="属性唯一">属性唯一</option>
            <option value="基数约束">基数约束</option>
            <option value="范围约束">范围约束</option>
          </select>
        </div>
        <div class="field">
          <label>定义域对象</label>
          <input v-model="ruleForm.domain" class="txt" placeholder="如 Site" />
        </div>
        <div class="field">
          <label>值域对象</label>
          <input v-model="ruleForm.range" class="txt" placeholder="如 Device" />
        </div>
        <div class="field">
          <label>条件表达式</label>
          <input v-model="ruleForm.drCond" class="txt mono" placeholder="如 capacityKw > 0" />
        </div>
        <div class="field">
          <label>组合方式</label>
          <select v-model="ruleForm.join">
            <option value="AND">AND</option>
            <option value="OR">OR</option>
          </select>
        </div>
        <div class="field">
          <label>失败提示</label>
          <input v-model="ruleForm.fail" class="txt" placeholder="校验失败提示语" />
        </div>
        <div class="field">
          <label>启用</label>
          <label class="row" style="height: 32px"><input v-model="ruleForm.on" type="checkbox" class="checkbox" /> 启用该规则</label>
        </div>
        <div class="field full">
          <label>说明</label>
          <input v-model="ruleForm.desc" class="txt" placeholder="规则业务含义" />
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="ruleModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitRule">{{ busy ? '保存中...' : '保存规则' }}</button>
      </template>
    </Modal>

    <!-- 数据类型弹窗：编辑业务数据类型的编码、基础类型、单位、精度/范围/长度、校验规则（正则/日期/枚举）与状态 -->
    <Modal v-model="dtypeModal" :title="dtypeForm.id ? '编辑业务数据类型' : '新增业务数据类型'" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>业务数据名称 *</label>
          <input v-model="dtypeForm.name" class="txt" placeholder="如 额定功率" />
        </div>
        <div class="field">
          <label>编码</label>
          <input v-model="dtypeForm.code" class="txt mono" placeholder="留空自动生成 DT-xx" />
        </div>
        <div class="field">
          <label>基础类型</label>
          <select v-model="dtypeForm.base">
            <option v-for="t in baseTypes" :key="t" :value="t">{{ t }}</option>
          </select>
        </div>
        <div class="field">
          <label>单位</label>
          <input v-model="dtypeForm.unit" class="txt" placeholder="如 kW / kWh / %" />
        </div>
        <div class="field">
          <label>总精度</label>
          <input v-model="dtypeForm.totalDigits" class="txt" placeholder="如 10" />
        </div>
        <div class="field">
          <label>小数位数</label>
          <input v-model="dtypeForm.precision" class="txt" placeholder="如 2" />
        </div>
        <div class="field">
          <label>最小值</label>
          <input v-model="dtypeForm.min" class="txt" placeholder="如 0" />
        </div>
        <div class="field">
          <label>最大值</label>
          <input v-model="dtypeForm.max" class="txt" placeholder="如 100" />
        </div>
        <div class="field">
          <label>最小长度</label>
          <input v-model="dtypeForm.minLen" class="txt" placeholder="如 1" />
        </div>
        <div class="field">
          <label>最大长度</label>
          <input v-model="dtypeForm.maxLen" class="txt" placeholder="如 32" />
        </div>
        <div class="field">
          <label>校验规则</label>
          <select v-model="dtypeForm.format">
            <option value="无校验">无校验</option>
            <option value="数值范围">数值范围</option>
            <option value="长度校验">长度校验</option>
            <option value="日期格式">日期格式</option>
            <option value="自定义正则表达式">自定义正则表达式</option>
            <option value="枚举值">枚举值</option>
          </select>
        </div>
        <div class="field">
          <label>日期格式</label>
          <input v-model="dtypeForm.dateFormat" class="txt" placeholder="如 yyyy-MM-dd" />
        </div>
        <div class="field full">
          <label>正则表达式</label>
          <input v-model="dtypeForm.regex" class="txt mono" placeholder="自定义正则校验时必填，如 ^[0-9]{18}$" />
        </div>
        <div class="field">
          <label>枚举类型</label>
          <select v-model="dtypeForm.enumType">
            <option value="">—</option>
            <option v-for="e in enums" :key="e.id" :value="e.name">{{ e.name }}</option>
          </select>
        </div>
        <div class="field">
          <label>枚举来源</label>
          <select v-model="dtypeForm.enumSource">
            <option value="当前项目">当前项目</option>
            <option value="平台公共">平台公共</option>
          </select>
        </div>
        <div class="field">
          <label>状态</label>
          <select v-model="dtypeForm.status">
            <option value="启用">启用</option>
            <option value="停用">停用</option>
          </select>
        </div>
        <div class="field full">
          <label>说明</label>
          <input v-model="dtypeForm.desc" class="txt" placeholder="业务含义说明" />
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="dtypeModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitDtype">{{ busy ? '保存中...' : '保存' }}</button>
      </template>
    </Modal>

    <!-- 术语弹窗：编辑术语名称、关联对象、定义与同义词 -->
    <Modal v-model="termModal" :title="termForm.id ? '编辑术语' : '新增术语'" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>术语名称 *</label>
          <input v-model="termForm.name" class="txt" placeholder="如 能源站点" />
        </div>
        <div class="field">
          <label>关联对象</label>
          <input v-model="termForm.obj" class="txt" placeholder="如 Site" />
        </div>
        <div class="field full">
          <label>定义</label>
          <textarea v-model="termForm.def" class="txt" rows="3" placeholder="术语业务定义"></textarea>
        </div>
        <div class="field full">
          <label>同义词</label>
          <input v-model="termForm.syn" class="txt" placeholder="多个同义词用逗号分隔" />
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="termModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitTerm">保存</button>
      </template>
    </Modal>

    <!-- 枚举弹窗：编辑枚举名称、说明与枚举值（每行一个或逗号分隔） -->
    <Modal v-model="enumModal" :title="enumForm.id ? '编辑枚举' : '新增枚举'" width="wide">
      <div class="form-grid">
        <div class="field">
          <label>枚举名称 *</label>
          <input v-model="enumForm.name" class="txt" placeholder="如 工单状态" />
        </div>
        <div class="field">
          <label>说明</label>
          <input v-model="enumForm.description" class="txt" placeholder="枚举用途说明" />
        </div>
        <div class="field full">
          <label>枚举值（每行一个或用逗号分隔）*</label>
          <textarea v-model="enumForm.itemsText" class="txt" rows="5" placeholder="待处理&#10;处理中&#10;已完成"></textarea>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="enumModal = false">取消</button>
        <button class="btn btn-primary" :disabled="busy" @click="submitEnum">保存</button>
      </template>
    </Modal>

    <!-- 版本弹窗：新建本体版本（版本号 + 更新说明，默认草稿状态，需再点击发布） -->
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
  </div>
</template>

<script setup lang="ts">
import { computed, defineAsyncComponent, onMounted, reactive, ref, watch } from 'vue'
import SourceModel from '../components/auto/SourceModel.vue'
import ChangeList from '../components/auto/ChangeList.vue'
import { api, type Draft } from '../components/auto/model'
import { ElMessage, ElMessageBox } from 'element-plus'
import Modal from '../components/Modal.vue'
import { useAuthStore } from '../stores/auth'
import { useRoute, useRouter } from 'vue-router'
import { http } from '../utils/http'

// 全量加载中标记（用于禁用刷新按钮）与表单提交中标记
const loading = ref(false)
const busy = ref(false)
// 当前激活页签，默认展示对象类型
const auth = useAuthStore()
const isAdmin = computed(() => auth.user?.roleCode === 'system')
const route = useRoute()
const router = useRouter()
const oldLink = route.query.tab === 'pv-m1' && isAdmin.value
const activeTab = ref(oldLink || route.query.tab === 'ai' ? 'ai' : route.query.tab === 'versions' ? 'versions' : 'objects')
const bySource = ref(oldLink || route.query.mode === 'source')
const sourceOpened = ref(bySource.value && activeTab.value === 'ai')
watch(bySource, value => { if (value) sourceOpened.value = true })
const reviewSequence = ref(0)
const rematchId = ref('')
const publishError = ref('')
/** 最近一次发布成功的版本号，用于在版本管理页展示同步 ABox 的后续引导 */
const lastPublished = ref('')
const draft = ref<Draft>()

// 属性可选的基础数据类型
const baseTypes = ['String', 'Integer', 'Decimal', 'Boolean', 'Date', 'DateTime', 'Enum']

// 本体概览统计（对象类型/关系/规则/语义资产数量）
const overview = ref<any>()
const autoEnabled = computed(() => isAdmin.value && overview.value?.autoModelEnabled === true)
// The earlier PV preview is a local-only extension and may be absent from a clean checkout.
const legacyModules = import.meta.glob('../components/PvM1Preview.vue')
const loadPreview = legacyModules['../components/PvM1Preview.vue']
const PvM1Preview = loadPreview ? defineAsyncComponent(loadPreview as () => Promise<any>) : null
const legacyEnabled = computed(() => !!PvM1Preview && isAdmin.value && !!overview.value && !autoEnabled.value)
watch(legacyEnabled, enabled => {
  if (enabled && oldLink) activeTab.value = 'pv-m1'
  else if (!enabled && activeTab.value === 'pv-m1') activeTab.value = 'ai'
})
// 各类本体资产列表
const objects = ref<any[]>([])
const relations = ref<any[]>([])
const rules = ref<any[]>([])
const dtypes = ref<any[]>([])
const terms = ref<any[]>([])
const enums = ref<any[]>([])
const versions = ref<any[]>([])

// 列表过滤条件：对象关键字/状态、关系关键字
const objectKeyword = ref('')
const objectStatusFilter = ref('')
const relationKeyword = ref('')

// 页签配置（含各页签数量角标，AI 辅助建模不显示数量）
const tabs = computed(() => [
  { key: 'objects', label: '对象类型', count: objects.value.length },
  { key: 'relations', label: '对象关系', count: relations.value.length },
  { key: 'rules', label: '约束规则', count: rules.value.length },
  { key: 'dtypes', label: '业务数据类型', count: dtypes.value.length },
  { key: 'terms', label: '术语与枚举', count: terms.value.length + enums.value.length },
  { key: 'versions', label: '版本管理', count: versions.value.length },
  { key: 'ai', label: 'AI 辅助建模' },
  ...(legacyEnabled.value ? [{ key: 'pv-m1', label: '光伏自动建模', count: undefined }] : []),
])

// 对象类型过滤结果：按状态精确匹配，并按中文名/名称/标识/父类/术语模糊匹配关键字
const filteredObjects = computed(() => {
  const kw = objectKeyword.value.trim().toLowerCase()
  return objects.value.filter((o) => {
    if (objectStatusFilter.value && o.status !== objectStatusFilter.value) return false
    if (!kw) return true
    return [o.cn, o.name, o.code, o.parent, o.term].some((v) => String(v || '').toLowerCase().includes(kw))
  })
})

// 对象关系过滤结果：按关系名称/标识/起止对象（含中文类型名）模糊匹配关键字
const filteredRelations = computed(() => {
  const kw = relationKeyword.value.trim().toLowerCase()
  if (!kw) return relations.value
  return relations.value.filter((r) =>
    [r.name, r.relationKey, r.subject, r.object, r.rev, typeName(r.subject), typeName(r.object)].some((v) => String(v || '').toLowerCase().includes(kw)),
  )
})

// 根据对象标识解析中文名称，未找到时回退为原始标识
function typeName(code: string) {
  const o = objects.value.find((x) => x.code === code)
  return o ? o.cn : code
}

// 并行加载本体全部数据（概览、对象、关系、规则、数据类型、术语、枚举、版本），
// 单项失败不影响其他数据展示，只要有失败即弹出错误提示
async function loadAll() {
  loading.value = true
  const results = await Promise.allSettled([
    http.get('/api/ontology/overview'),
    http.get('/api/ontology/objects'),
    http.get('/api/ontology/relations'),
    http.get('/api/ontology/rules'),
    http.get('/api/ontology/dtypes'),
    http.get('/api/ontology/terms'),
    http.get('/api/ontology/enums'),
    http.get('/api/ontology/versions'),
  ])
  const setters: Array<(v: any) => void> = [
    (v) => (overview.value = v || {}),
    (v) => (objects.value = v || []),
    (v) => (relations.value = v || []),
    (v) => (rules.value = v || []),
    (v) => (dtypes.value = v || []),
    (v) => (terms.value = v || []),
    (v) => (enums.value = v || []),
    (v) => (versions.value = v || []),
  ]
  let failed = false
  results.forEach((r, i) => {
    if (r.status === 'fulfilled') {
      setters[i](r.value)
    } else {
      failed = true
    }
  })
  if (failed) ElMessage.error('部分本体数据加载失败，请检查后端服务状态')
  loading.value = false
}

// 对象
// 对象类型弹窗状态与表单（editing=true 表示编辑模式，此时对象标识不可修改）
const objectModal = ref(false)
const objectForm = reactive<any>({ editing: false, code: '', name: '', parent: '物理对象', source: '本体建模', status: '草稿', term: '', desc: '', attributes: [] })

// 打开对象类型弹窗：传入 o 为编辑（回填基础信息与属性列表），否则新增
function openObjectModal(o?: any) {
  objectForm.editing = !!o
  objectForm.code = o?.code || ''
  objectForm.name = o?.cn || ''
  objectForm.parent = o?.parent || '物理对象'
  objectForm.source = o?.source || '本体建模'
  objectForm.status = o?.status || '草稿'
  objectForm.term = o?.term || ''
  objectForm.desc = o?.desc || ''
  objectForm.attributes = (o?.attrs || []).map((a: any) => ({
    key: a.key,
    name: a.name,
    type: a.type || 'String',
    req: a.req || '否',
    card: a.card || '1:1',
    dt: a.dt || '',
    rule: a.rule === '—' ? '' : a.rule || '',
    desc: a.desc || '',
  }))
  objectModal.value = true
}

// 在对象属性编辑表格中追加一行空白属性
function addAttrRow() {
  objectForm.attributes.push({ key: '', name: '', type: 'String', req: '否', card: '1:1', dt: '', rule: '', desc: '' })
}

// 保存对象类型：过滤空属性行后，编辑走 PUT /api/ontology/objects/{code}，新增走 POST /api/ontology/objects，
// 保存成功后后端会同步 Schema 并刷新全部数据
async function submitObject() {
  if (!objectForm.code.trim() || !objectForm.name.trim()) {
    ElMessage.warning('请填写对象标识与中文名称')
    return
  }
  busy.value = true
  try {
    const payload = {
      code: objectForm.code.trim(),
      name: objectForm.name.trim(),
      cn: objectForm.name.trim(),
      parent: objectForm.parent,
      source: objectForm.source,
      status: objectForm.status,
      term: objectForm.term,
      desc: objectForm.desc,
      attributes: objectForm.attributes
        .filter((a: any) => a.key.trim() || a.name.trim())
        .map((a: any) => ({ ...a, rule: a.rule || '—' })),
    }
    if (objectForm.editing) {
      await http.put(`/api/ontology/objects/${encodeURIComponent(objectForm.code)}`, payload)
    } else {
      await http.post('/api/ontology/objects', payload)
    }
    ElMessage.success('对象类型已保存并同步 Schema')
    objectModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除对象类型（二次确认；若被关系引用后端会拒绝删除）
async function removeObject(o: any) {
  try {
    await ElMessageBox.confirm(`确认删除对象类型「${o.cn}（${o.code}）」？若被关系引用将无法删除。`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/ontology/objects/${encodeURIComponent(o.code)}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 关系
// 对象关系弹窗状态与表单
const relationModal = ref(false)
const relationForm = reactive<any>({ editing: false, relationKey: '', name: '', subject: '', object: '', card: '1:N', target: '默认建模目标', reversible: true, rev: '', status: '已发布', desc: '' })

// 打开对象关系弹窗：传入 r 为编辑，否则新增
function openRelationModal(r?: any) {
  relationForm.editing = !!r
  relationForm.relationKey = r?.relationKey || ''
  relationForm.name = r?.name || ''
  relationForm.subject = r?.subject || ''
  relationForm.object = r?.object || ''
  relationForm.card = r?.card || '1:N'
  relationForm.target = r?.target || '默认建模目标'
  relationForm.reversible = r ? !!r.reversible : true
  relationForm.rev = r?.rev || ''
  relationForm.status = r?.status || '已发布'
  relationForm.desc = r?.desc || ''
  relationModal.value = true
}

// 保存对象关系：校验必填项与可逆关系的反向名称，编辑走 PUT /api/ontology/relations/{key}，新增走 POST
async function submitRelation() {
  if (!relationForm.name.trim() || !relationForm.subject || !relationForm.object) {
    ElMessage.warning('请填写关系名称、起点类型与终点类型')
    return
  }
  if (relationForm.reversible && !relationForm.rev.trim()) {
    ElMessage.warning('可逆关系必须填写反向名称')
    return
  }
  busy.value = true
  try {
    const payload = { ...relationForm }
    if (relationForm.editing) {
      await http.put(`/api/ontology/relations/${encodeURIComponent(relationForm.relationKey)}`, payload)
    } else {
      await http.post('/api/ontology/relations', payload)
    }
    ElMessage.success('对象关系已保存并同步 Schema')
    relationModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除对象关系（二次确认后删除并刷新数据）
async function removeRelation(r: any) {
  try {
    await ElMessageBox.confirm(`确认删除关系「${r.name}（${r.relationKey}）」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/ontology/relations/${encodeURIComponent(r.relationKey)}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 规则
// 约束规则弹窗状态与表单（id=0 表示新增）
const ruleModal = ref(false)
const ruleForm = reactive<any>({ id: 0, name: '', type: '模型公理', expr: '', level: 'warn', axType: '', domain: '', range: '', drCond: '', join: 'AND', fail: '', on: true, desc: '' })

// 打开约束规则弹窗：传入 r 为编辑，否则新增
function openRuleModal(r?: any) {
  Object.assign(ruleForm, {
    id: r?.id || 0,
    name: r?.name || '',
    type: r?.type || '模型公理',
    expr: r?.expr || '',
    level: r?.level || 'warn',
    axType: r?.axType || '',
    domain: r?.domain || '',
    range: r?.range || '',
    drCond: r?.drCond || '',
    join: r?.join || 'AND',
    fail: r?.fail || '',
    on: r ? !!r.on : true,
    desc: r?.desc || '',
  })
  ruleModal.value = true
}

// 保存约束规则：有 id 走 PUT 更新，否则 POST 新增
async function submitRule() {
  if (!ruleForm.name.trim() || !ruleForm.expr.trim()) {
    ElMessage.warning('请填写规则名称与表达式')
    return
  }
  busy.value = true
  try {
    if (ruleForm.id) {
      await http.put(`/api/ontology/rules/${ruleForm.id}`, { ...ruleForm })
    } else {
      await http.post('/api/ontology/rules', { ...ruleForm })
    }
    ElMessage.success('规则已保存')
    ruleModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 切换规则启用/停用状态，成功后同步更新本地状态
async function toggleRule(r: any) {
  try {
    await http.post(`/api/ontology/rules/${r.id}/toggle`, { enabled: !r.on })
    r.on = !r.on
    ElMessage.success(r.on ? '规则已启用' : '规则已停用')
  } catch (e: any) {
    ElMessage.error(e?.message || '操作失败')
  }
}

// 删除约束规则（二次确认后删除并刷新数据）
async function removeRule(r: any) {
  try {
    await ElMessageBox.confirm(`确认删除规则「${r.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/ontology/rules/${r.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 数据类型
// 业务数据类型弹窗状态与表单（id=0 表示新增）
const dtypeModal = ref(false)
const dtypeForm = reactive<any>({
  id: 0, code: '', name: '', base: 'Decimal', unit: '', totalDigits: '', precision: '', min: '', max: '', minLen: '', maxLen: '',
  format: '无校验', dateFormat: '', regex: '', enumType: '', enumSource: '当前项目', status: '启用', desc: '',
})

// 打开业务数据类型弹窗：传入 d 为编辑，否则新增
function openDtypeModal(d?: any) {
  Object.assign(dtypeForm, {
    id: d?.id || 0,
    code: d?.code || '',
    name: d?.name || '',
    base: d?.base || 'Decimal',
    unit: d?.unit || '',
    totalDigits: d?.totalDigits || '',
    precision: d?.precision || '',
    min: d?.min || '',
    max: d?.max || '',
    minLen: d?.minLen || '',
    maxLen: d?.maxLen || '',
    format: d?.format || '无校验',
    dateFormat: d?.dateFormat || '',
    regex: d?.regex || '',
    enumType: d?.enumType || '',
    enumSource: d?.enumSource || '当前项目',
    status: d?.status || '启用',
    desc: d?.desc || '',
  })
  dtypeModal.value = true
}

// 保存业务数据类型：有 id 走 PUT 更新，否则 POST 新增
async function submitDtype() {
  if (!dtypeForm.name.trim()) {
    ElMessage.warning('请填写业务数据名称')
    return
  }
  busy.value = true
  try {
    if (dtypeForm.id) {
      await http.put(`/api/ontology/dtypes/${dtypeForm.id}`, { ...dtypeForm })
    } else {
      await http.post('/api/ontology/dtypes', { ...dtypeForm })
    }
    ElMessage.success('业务数据类型已保存')
    dtypeModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除业务数据类型（二次确认；被属性引用时后端会拒绝删除）
async function removeDtype(d: any) {
  try {
    await ElMessageBox.confirm(`确认删除业务数据类型「${d.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/ontology/dtypes/${d.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 术语
// 业务术语弹窗状态与表单（id=0 表示新增）
const termModal = ref(false)
const termForm = reactive<any>({ id: 0, name: '', def: '', syn: '', obj: '' })

// 打开术语弹窗：传入 t 为编辑，否则新增
function openTermModal(t?: any) {
  Object.assign(termForm, { id: t?.id || 0, name: t?.name || '', def: t?.def || '', syn: t?.syn || '', obj: t?.obj || '' })
  termModal.value = true
}

// 保存术语：有 id 走 PUT 更新，否则 POST 新增
async function submitTerm() {
  if (!termForm.name.trim()) {
    ElMessage.warning('请填写术语名称')
    return
  }
  busy.value = true
  try {
    if (termForm.id) await http.put(`/api/ontology/terms/${termForm.id}`, { ...termForm })
    else await http.post('/api/ontology/terms', { ...termForm })
    ElMessage.success('术语已保存')
    termModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除术语（二次确认后删除并刷新数据）
async function removeTerm(t: any) {
  try {
    await ElMessageBox.confirm(`确认删除术语「${t.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/ontology/terms/${t.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '删除失败')
  }
}

// 枚举
// 枚举弹窗状态与表单（itemsText 以换行拼接枚举值文本）
const enumModal = ref(false)
const enumForm = reactive<any>({ id: 0, name: '', description: '', itemsText: '' })

// 打开枚举弹窗：传入 e 为编辑（枚举值数组转成换行文本），否则新增
function openEnumModal(e?: any) {
  Object.assign(enumForm, { id: e?.id || 0, name: e?.name || '', description: e?.description || '', itemsText: (e?.items || []).join('\n') })
  enumModal.value = true
}

// 保存枚举：按换行/逗号拆分枚举值并校验非空，有 id 走 PUT 更新，否则 POST 新增
async function submitEnum() {
  if (!enumForm.name.trim()) {
    ElMessage.warning('请填写枚举名称')
    return
  }
  const items = enumForm.itemsText.split(/[\n,，]/).map((s: string) => s.trim()).filter(Boolean)
  if (!items.length) {
    ElMessage.warning('请至少填写一个枚举值')
    return
  }
  busy.value = true
  try {
    const payload = { name: enumForm.name.trim(), description: enumForm.description, items }
    if (enumForm.id) await http.put(`/api/ontology/enums/${enumForm.id}`, payload)
    else await http.post('/api/ontology/enums', payload)
    ElMessage.success('枚举已保存')
    enumModal.value = false
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '保存失败')
  } finally {
    busy.value = false
  }
}

// 删除枚举（二次确认后删除并刷新数据）
async function removeEnum(e: any) {
  try {
    await ElMessageBox.confirm(`确认删除枚举「${e.name}」？`, '删除确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await http.del(`/api/ontology/enums/${e.id}`)
    ElMessage.success('已删除')
    await loadAll()
  } catch (err: any) {
    ElMessage.error(err?.message || '删除失败')
  }
}

// 版本
// 新建版本弹窗状态与表单
function mayPublish(v: any) {
  if (v.recoveryAction) return v.recoveryAction === 'publish' && (!v.autoModel || isAdmin.value)
  return v.status === '草稿' && (!v.autoModel || autoEnabled.value)
}
function mayRollback(v: any) {
  if (v.recoveryAction) return v.recoveryAction === 'rollback' && (!v.autoModel || isAdmin.value)
  return v.canRollback === true && v.status !== '草稿' && (!v.autoModel || autoEnabled.value)
}

async function viewChanges(v: any) {
  busy.value = true
  try {
    draft.value = await http.get(api + '/versions/' + v.id + '/changes')
  } catch (e) {
    ElMessage.error(e.message)
  } finally { busy.value = false }
}
async function reviewAgain() {
  rematchId.value = draft.value.jobId
  draft.value = undefined
  await router.replace({ path:'/ontology', query:{ tab:'ai', mode:'source', jobId:rematchId.value } })
  bySource.value = true
  reviewSequence.value++
  activeTab.value = 'ai'
}
async function showVersions() {
  activeTab.value = 'versions'
  await router.replace({ path:'/ontology', query:{ tab:'versions' } })
  await loadAll()
}
const versionModal = ref(false)
const versionForm = reactive({ version: '', note: '' })

// 打开新建版本弹窗并清空表单
function openVersionModal() {
  versionForm.version = ''
  versionForm.note = ''
  versionModal.value = true
}

// 创建版本：POST /api/ontology/versions 生成草稿状态的新版本记录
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
    await loadAll()
  } catch (e: any) {
    ElMessage.error(e?.message || '创建失败')
  } finally {
    busy.value = false
  }
}

// 发布版本：确认后调用 /api/ontology/versions/{id}/publish，生成模型快照并写入 Fuseki Schema 命名图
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
    await loadAll()
  } catch (e: any) {
    publishError.value = `版本 ${v.version} 发布未完成。${e?.message || '请核对实际状态。'}`
    await loadAll()
  } finally {
    busy.value = false
  }
}

// 回滚版本：确认后调用 /api/ontology/versions/{id}/rollback，恢复该版本模型快照并重写 Schema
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
    await loadAll()
  } catch (e: any) {
    publishError.value = `版本 ${v.version} 回滚未完成。${e?.message || '请核对实际状态。'}`
    await loadAll()
  } finally {
    busy.value = false
  }
}

// AI 辅助建模
// 业务描述输入、AI 生成中标记、AI 建议结果（含 objects / relations / rules）
const aiDescription = ref('')
const aiLoading = ref(false)
const aiResult = ref<any>(null)

// 请求 AI 生成建模建议：POST /api/ontology/ai/suggest，失败时清空结果并提示（未配置 LLM Key 时返回 60001）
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

// 应用 AI 建议：确认后 POST /api/ontology/ai/apply 写入对象/关系/规则（后端自动跳过已存在项），
// 成功后清空预览、刷新数据并切回对象类型页签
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
    await loadAll()
    activeTab.value = 'objects'
  } catch (e: any) {
    ElMessage.error(e?.message || '应用失败')
  } finally {
    busy.value = false
  }
}

onMounted(loadAll)
</script>
