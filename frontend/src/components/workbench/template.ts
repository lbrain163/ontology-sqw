// 简易表单和专业画布操作同一份图。只有新建时生成节点，切换模式不会重建图。
export const relatedTypes = [
  { code: 'Project', name: '项目', hint: '项目归属与站点清单' },
  { code: 'Site', name: '站点', hint: '站点业务类型、挂载设备' },
  { code: 'Device', name: '设备', hint: '包含备电、油机等子类' },
  { code: 'BackupPower', name: '备电设备', hint: '按备电设备类型查询' },
]

export const sampleQuestions = [
  '智慧能源一期有哪些站点？',
  '南京江宁备电点有哪些设备？',
  'BP-01 属于哪个站点、哪个项目？',
]

export const templateName = '备电问数工作流'

export function backupGraph() {
  const nodes = [
    { id: 'start_1', type: 'start', label: '开始', config: { description: '接收本轮问题和对话历史' } },
    {
      id: 'ontology_1', type: 'ontology', label: '本体查询',
      config: {
        mode: 'related', objectTypes: relatedTypes.map(t => t.code), keyword: '{{question}}', limit: 20,
        description: '按项目、站点和设备的关联查询图谱',
      },
    },
    {
      id: 'llm_1', type: 'llm', label: '生成回答',
      config: {
        systemPrompt: '你是备电问数助手。仅依据本轮本体查询的实际结果回答，给出对象名称、编号和关联依据。区分备电业务站点和备电设备。图谱记录不代表实时状态。若对象不明确，请用户补充。未查到数据时明确说明，切勿编造。',
        userPrompt: '{{question}}', description: '根据本轮查询结果组织中文回答',
      },
    },
    { id: 'end_1', type: 'end', label: '结束', config: { description: '返回回答' } },
  ].map((n, i) => ({ ...n, position: { x: 50 + i * 205, y: 150 } }))
  return {
    nodes,
    edges: nodes.slice(1).map((n, i) => ({ id: 'path_' + i, source: nodes[i].id, target: n.id })),
  }
}

export function simpleSteps(nodes: any[], edges: any[]) {
  if (nodes.length !== 4 || edges.length !== 3) return null
  const steps = ['start', 'ontology', 'llm', 'end'].map(type => nodes.find(n => n.data.kind === type))
  if (steps.some(n => !n) || new Set(steps.map(n => n.id)).size !== 4) return null
  if (!steps.slice(1).every((n, i) => edges.some(e => e.source === steps[i].id && e.target === n.id))) return null
  const query = steps[1].data.config
  const sources = steps[2].data.config.contextSources
  if (query.mode !== 'related' || (query.keyword && query.keyword !== '{{question}}')) return null
  if (!Array.isArray(query.objectTypes) || query.objectTypes.some((code: string) => !relatedTypes.some(t => t.code === code))) return null
  if (Array.isArray(sources) && !sources.includes(steps[1].id)) return null
  return steps
}

export function scopeWarning(objectTypes: string[]) {
  const types = new Set(objectTypes)
  if (!types.size) return '至少选择一种本体对象。'
  if (!types.has('Site') && types.has('Project') && (types.has('Device') || types.has('BackupPower'))) {
    return '查询项目和设备的关联需要同时选择站点。'
  }
  return ''
}
