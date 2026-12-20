<!--
  通用模态弹窗组件
  通过 v-model（modelValue）控制显隐，支持标题、宽度档位（wide / xwide）、默认插槽内容与 footer 插槽。
  使用 Teleport 挂载到 body，避免被父级布局的 overflow/层级影响。
-->
<template>
  <Teleport to="body">
    <!-- 遮罩层：点击遮罩自身（非弹窗内容）关闭弹窗 -->
    <div v-if="modelValue" class="modal-mask" @click.self="close">
      <!-- 弹窗主体：按 width 属性应用宽度档位样式类 -->
      <div class="modal-box" :class="sizeClass">
        <!-- 弹窗头部：标题 + 关闭按钮 -->
        <div class="modal-head">
          <div class="modal-title">{{ title }}</div>
          <div class="modal-close" @click="close">×</div>
        </div>
        <!-- 弹窗内容区：默认插槽 -->
        <div class="modal-body">
          <slot />
        </div>
        <!-- 弹窗底部操作区：仅当父组件传入 footer 插槽时渲染 -->
        <div v-if="$slots.footer" class="modal-foot">
          <slot name="footer" />
        </div>
      </div>
    </div>
  </Teleport>
</template>

<script setup lang="ts">
import { computed } from 'vue'

/**
 * 组件入参
 * - modelValue：弹窗显隐状态（v-model 绑定）
 * - title：弹窗标题
 * - width：宽度档位，'wide' 或 'xwide'，其他值使用默认宽度
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  title: { type: String, default: '' },
  width: { type: String, default: '' },
})
/** 声明 update:modelValue 事件，用于 v-model 双向绑定 */
const emit = defineEmits(['update:modelValue'])

/** 根据 width 属性计算弹窗宽度样式类 */
const sizeClass = computed(() => (props.width === 'wide' ? 'wide' : props.width === 'xwide' ? 'xwide' : ''))

/**
 * 关闭弹窗：向父组件发出 update:modelValue=false，由父组件更新绑定状态。
 */
function close() {
  emit('update:modelValue', false)
}
</script>
