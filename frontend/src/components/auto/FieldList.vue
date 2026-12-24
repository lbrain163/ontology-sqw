<template>
  <div class="fields" tabindex="0">
    <details v-for="table in tables" :key="table.tableId" :open="tables.length === 1">
      <summary><b>{{ table.label || table.name }}</b> · {{ table.columns.length }} 个字段　<code>{{ table.name }}</code></summary>
      <table>
        <thead><tr><th>授权字段</th><th>类型</th><th>已审核说明</th></tr></thead>
        <tbody>
          <tr v-for="col in table.columns" :key="col.name">
            <td><code>{{ col.name }}</code></td><td>{{ col.data_type }}</td><td>{{ col.description || '—' }}</td>
          </tr>
        </tbody>
      </table>
    </details>
  </div>
</template>
<script setup lang="ts">
import type { Table } from './model'
defineProps<{ tables: Table[] }>()
</script>
<style scoped>
.fields { max-height: 47vh; overflow: auto; font-size: 13px; border: 1px solid var(--line); border-radius: 8px; overflow-wrap: anywhere }
summary { cursor: pointer; padding: 10px 12px; color: var(--primary-dark); background: #faf9fe }
details + details { border-top: 1px solid var(--line) }
code { color: var(--text-2); font-size: 12px }
</style>
