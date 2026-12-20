<!--
  通用 ECharts 图表容器组件
  通过 option 属性传入 ECharts 配置，组件负责实例化、更新、自适应尺寸与销毁。
-->
<template>
  <!-- 图表挂载节点：宽度占满父容器，高度由 height 属性控制 -->
  <div ref="el" :style="{ width: '100%', height: height }"></div>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts'

/**
 * 组件入参
 * - option：ECharts 配置项对象（深度监听，变化时自动重绘）
 * - height：图表容器高度（CSS 长度值，默认 260px）
 */
const props = defineProps({
  option: { type: Object, default: () => ({}) },
  height: { type: String, default: '260px' },
})

/** 图表容器 DOM 引用 */
const el = ref<HTMLElement | null>(null)
/** ECharts 实例（懒创建） */
let chart: echarts.ECharts | null = null
/** 容器尺寸监听器，用于在布局变化时自适应重绘 */
let observer: ResizeObserver | null = null

/**
 * 渲染/更新图表：
 * 首次调用时初始化 ECharts 实例；随后以 notMerge=true 全量应用 option 并触发 resize 适配容器。
 */
function render() {
  if (!el.value) return
  if (!chart) {
    chart = echarts.init(el.value)
  }
  if (props.option) {
    chart.setOption(props.option as any, true)
  }
  chart.resize()
}

/**
 * 窗口尺寸变化处理：通知 ECharts 重新计算尺寸。
 */
function handleResize() {
  chart?.resize()
}

// 挂载后完成首次渲染，并注册窗口 resize 监听与容器 ResizeObserver 自适应
onMounted(() => {
  render()
  window.addEventListener('resize', handleResize)
  if (el.value && typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(() => chart?.resize())
    observer.observe(el.value)
  }
})

// 深度监听 option 变化，数据更新时重新渲染图表
watch(
  () => props.option,
  () => render(),
  { deep: true },
)

// 卸载前清理监听器、断开观察器并销毁图表实例，防止内存泄漏
onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  observer?.disconnect()
  chart?.dispose()
  chart = null
})
</script>
