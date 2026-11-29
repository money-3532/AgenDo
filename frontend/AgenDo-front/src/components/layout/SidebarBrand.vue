<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import lottie from 'lottie-web/build/player/lottie_light'
import AppIcon from '@/components/ui/AppIcon.vue'
import logoData from '@/assets/logo.json'

defineProps({
  collapsed: { type: Boolean, default: false },
})
defineEmits(['toggle'])

const logoRef = ref(null)
let logoAnim = null

onMounted(() => {
  logoAnim = lottie.loadAnimation({
    container: logoRef.value,
    renderer: 'svg',
    loop: false,
    autoplay: false,
    animationData: logoData,
  })
  // 只播放彩色 logo 的入场段（白色段为深色底版本，浅色侧栏下不可见）
  // 入场动画在局部第 40.8 帧完成、彩色层从全局第 18 帧开始，因此第 59 帧是完整可见的静态画面
  const FREEZE_FRAME = 59
  logoAnim.playSegments([18, 60], false)
  // 动画结束后强制回到可见定格帧，避免停在段尾时图形被隐藏
  logoAnim.addEventListener('complete', () => {
    logoAnim.goToAndStop(FREEZE_FRAME, true)
  })
})

onBeforeUnmount(() => {
  logoAnim?.destroy()
  logoAnim = null
})
</script>

<template>
  <div class="brand" :class="{ 'brand--collapsed': collapsed }">
    <div class="brand__identity">
      <div class="brand__logo">
        <div ref="logoRef" class="brand__lottie" aria-label="AgenDo"></div>
      </div>
      <span v-if="!collapsed" class="brand__name">AgenDo</span>
    </div>
    <button v-if="!collapsed" class="brand__toggle" type="button" aria-label="收起侧栏" @click="$emit('toggle')">
      <AppIcon name="panel-left-close" :size="18" />
    </button>
  </div>
</template>

<style scoped>
.brand {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.brand--collapsed {
  justify-content: center;
}

.brand__identity {
  display: flex;
  align-items: center;
  gap: var(--space-10);
}

.brand__logo {
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 34px;
  height: 34px;
}

/* Lottie 源文件画布 512px，图形约占中间 1/3，放大画布后居中使图形恰好落在 34px 盒子内 */
.brand__lottie {
  width: 84px;
  height: 84px;
  flex-shrink: 0;
}

.brand__name {
  font-size: var(--font-size-22);
  font-weight: var(--font-weight-bold);
  line-height: var(--line-height-base);
  color: var(--color-text-primary);
}

.brand__toggle {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  border-radius: var(--radius-8);
  color: var(--color-text-secondary);
}

.brand__toggle:hover {
  background: var(--color-bg-card);
}
</style>
