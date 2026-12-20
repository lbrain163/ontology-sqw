<!-- 应用根组件：仅承载路由出口，具体页面由 router 根据当前路径渲染 -->
<template>
  <router-view />
</template>

<script setup lang="ts">
// 根组件无额外逻辑，所有布局与页面由路由系统（router/index.ts）驱动
</script>
