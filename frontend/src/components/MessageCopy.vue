<template>
  <button v-if="text?.trim()" type="button" class="message-copy" :title="label" :aria-label="label"
    @mousedown.prevent @click="copy">
    <CopyDocument aria-hidden="true" />
  </button>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { CopyDocument } from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'

const props = defineProps<{ text?: string; role: string }>()
const label = computed(() => props.role === 'user' ? '复制问题' : '复制回答')

// 本地 HTTP 或禁用 Clipboard API 的浏览器可能仍支持选区复制。
// 临时文本框留在当前抽屉内，以免被焦点限制拦截。
function copySelection(container: HTMLElement, text: string) {
  const previous = document.activeElement
  const field = document.createElement('textarea')
  field.value = text
  field.readOnly = true
  field.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;opacity:0;pointer-events:none'
  container.appendChild(field)
  try {
    field.focus({ preventScroll: true })
    field.select()
    return document.execCommand('copy')
  } catch {
    return false
  } finally {
    field.remove()
    if (previous instanceof HTMLElement) previous.focus({ preventScroll: true })
  }
}

async function copy(event: MouseEvent) {
  const text = props.text
  if (!text?.trim()) return
  const button = event.currentTarget as HTMLButtonElement
  try {
    await navigator.clipboard.writeText(text)
  } catch {
    if (!button.parentElement || !copySelection(button.parentElement, text)) {
      ElMessage.warning('复制失败，请选中消息正文后手动复制')
      return
    }
  }
  ElMessage.success({ message: '已复制', duration: 1200, grouping: true })
}
</script>

<style scoped>
.message-copy {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  align-self: flex-start;
  flex: none;
  width: 28px;
  height: 28px;
  margin-top: 7px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: #788398;
  cursor: pointer;
}
.message-copy svg { width: 15px; height: 15px }
.message-copy:hover, .message-copy:focus-visible {
  color: var(--primary-dark);
  background: var(--primary-soft);
}
</style>
