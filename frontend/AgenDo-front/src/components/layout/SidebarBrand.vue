<script>
// 记录本次会话是否已播放入场动画：侧栏收起 / 展开会卸载再挂载组件，避免重复播放
let logoEnterPlayed = false
</script>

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
// 入场动画在局部第 40.8 帧完成、彩色层从全局第 18 帧开始，因此第 59 帧是完整可见的静态画面
const FREEZE_FRAME = 59

onMounted(() => {
  logoAnim = lottie.loadAnimation({
    container: logoRef.value,
    renderer: 'svg',
    loop: false,
    autoplay: false,
    animationData: logoData,
  })
  // 已播放过则直接定格在最终画面，不再重播
  if (logoEnterPlayed) {
    logoAnim.goToAndStop(FREEZE_FRAME, true)
    return
  }
  // 只播放入场段 [18, 60]；forceFlag 必须为 true，否则该段会追加在默认的 [0, 150] 之后，看起来像播了两次
  logoAnim.playSegments([18, 60], true)
  // 动画结束后强制回到可见定格帧，避免停在段尾时图形被隐藏
  logoAnim.addEventListener('complete', () => {
    logoEnterPlayed = true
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
