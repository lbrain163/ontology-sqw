export const api = '/api/ontology/auto'

export interface Source {
  sourceId: number
  name: string
  database: string
  bindingId: 'energy' | 'pv' | 'jdbc'
  available: boolean
  enabled: boolean
  reason: string
  revision: string
  tableCount: number
  fieldCount: number
  canReview: boolean
  canImport: boolean
}
export interface Table {
  tableId: string
  name: string
  label: string
  columns: { name: string, data_type: string, description: string }[]
}
export interface Catalog { tables: Table[], revision: string }
export interface Scope extends Catalog {
  scopeId: string
  sourceId: number
  sourceName: string
  database: string
  models: { chat: string, embed: string }
  fieldCount: number
  expiresAt: string
}
interface Candidate { candidateId: string, table: string, name: string, evidence: string }
interface Match {
  name: string
  code: string
  parent: string
  reasons: string[]
  differences: string[]
  attributes: { name: string, attrKey: string, baseType: string }[]
}
interface ObjectCandidate extends Candidate { code: string, description: string, matches?: Match[] }
interface AttributeCandidate extends Candidate { ownerId: string, column: string, attrKey: string, baseType: string }
interface RelationCandidate extends Candidate {
  subjectId: string
  objectId: string
  column: string
  targetTable: string
  targetColumn: string
  relationKey: string
  cardinality: string
}
export interface Job {
  jobId: string
  state: 'queued' | 'running' | 'ready' | 'partial' | 'failed'
  scope: Scope
  stage: string
  warnings: string[]
  baseRevision: string
  candidates: { objects: ObjectCandidate[], attributes: AttributeCandidate[], relations: RelationCandidate[] }
}
export interface Decisions {
  objects: ({ candidateId: string } & (
    { action: 'create', code: string, name: string } | { action: 'reuse', targetCode: string, targetName?: string }
  ))[]
  attributes: Pick<AttributeCandidate, 'candidateId' | 'ownerId' | 'attrKey' | 'name' | 'baseType'>[]
  relations: (Pick<RelationCandidate, 'candidateId' | 'subjectId' | 'objectId' | 'relationKey' | 'name' | 'cardinality'> & { reason: string })[]
}
export interface Draft {
  versionId: number
  jobId: string
  state: string
  sourceName: string
  tables: string[]
  changes: Decisions
}
export interface Report {
  source: string
  completed: string
  report: string
  message: string
  reviewId?: string
  state?: string
}
export interface ExistingObject {
  code: string
  cn: string
  parent: string
  attrs: { key: string, name: string, type: string }[]
}
export interface ExistingRelation { subject: string, object: string, name: string, rev: string, relationKey: string }

export function usable(source?: Source) {
  return source?.available && source.enabled && source.tableCount > 0
}
export function unavailable(source: Source) {
  return source.reason || (!source.enabled ? '已停用建模' : !source.available ? '连接不可用' : '尚未授权业务表')
}
export function requestId() {
  return Array.from(crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2, '0')).join('')
}
export const types: Record<string, string> = {
  String: '文本', Integer: '整数', Number: '数值', Decimal: '小数', Boolean: '布尔', Date: '日期', DateTime: '日期时间', Enum: '枚举',
}

// Ephemeral hand-off for a round trip to settings. The login object changes on logout.
// Never put field lists, credentials, or model output in browser storage or URLs.
export type Selection = Pick<Source, 'sourceId' | 'revision'> & { tableIds: string[] }
export const pendingSelection = new WeakMap<object, Selection>()
