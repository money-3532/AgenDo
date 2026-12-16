<script setup>
import { computed, defineAsyncComponent } from 'vue'
import { useRoute } from 'vue-router'

/** three.js 体积较大，桌宠延后加载，不拖慢首屏 */
const DesktopPet = defineAsyncComponent(() => import('@/components/pet/DesktopPet.vue'))
const route = useRoute()
/** 桌宠挂在路由出口之外，切页不重载模型；登录相关页面不打扰 */
const showPet = computed(() => !route.meta.public)
</script>

<template>
  <router-view />
  <DesktopPet v-if="showPet" />
</template>
