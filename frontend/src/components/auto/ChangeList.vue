<template>
  <div class="change-list">
    <div v-for="o in changes.objects.filter(x => x.action === 'create')" :key="o.candidateId">
      <span class="tag">新增对象</span><b>{{ name(o.candidateId) }}</b>
    </div>
    <div v-for="a in changes.attributes" :key="a.candidateId">
      <span class="tag">补充属性</span><b>{{ name(a.ownerId) }} · {{ a.name }}</b>{{ types[a.baseType] || a.baseType }}
    </div>
    <div v-for="r in changes.relations" :key="r.candidateId">
      <span class="tag">新增关系</span><b>{{ name(r.subjectId) }} → {{ r.name }} → {{ name(r.objectId) }}</b>{{ r.cardinality }} {{ r.reason }}
    </div>
    <details>
      <summary>查看对象和变更标识</summary>
      <p v-for="o in changes.objects" :key="o.candidateId">{{ name(o.candidateId) }} · {{ o.action === 'create' ? o.code : '复用 ' + o.targetCode }}</p>
      <p v-for="a in changes.attributes" :key="a.candidateId">{{ a.name }} · {{ a.attrKey }} · {{ a.baseType }}</p>
      <p v-for="r in changes.relations" :key="r.candidateId">{{ r.name }} · {{ r.relationKey }}</p>
    </details>
  </div>
</template>
<script setup lang="ts">
import { types, type Decisions, type ExistingObject } from './model'
const props = defineProps<{ changes: Decisions, objects: ExistingObject[] }>()
function name(id: string) {
  const o = props.changes.objects.find(x => x.candidateId === id)
  return !o ? '待核对' : o.action === 'create' ? o.name : o.targetName || props.objects.find(t => t.code === o.targetCode)?.cn || o.targetCode
}
</script>
<style scoped>
.change-list { font-size: 13px; color: var(--text-2); margin: 12px 0; overflow-wrap: anywhere; line-height: 1.65 }
.change-list div { display: flex; align-items: center; gap: 12px; border-top: 1px solid var(--line); padding: 10px 0 }
summary { cursor: pointer; color: var(--primary-dark); font-size: 12px }
</style>
