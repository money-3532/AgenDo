<script>
// 记录本次会话是否已播放入场动画：组件卸载再挂载时不再重播
let logoEnterPlayed = false
</script>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import lottie from 'lottie-web/build/player/lottie_light'
import logoData from '@/assets/logo.json'

const props = defineProps({ size: { type: Number, default: 34 } })
const logoRef = ref(null)
let logoAnim = null
// Lottie 画布内图形约占中间 1/3，按 84 / 34 的比例放大画布，图形才与盒子尺寸匹配
const lottieSize = computed(() => Math.round(props.size * 2.47))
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
  <div class="brand-logo" :style="{ width: size + 'px', height: size + 'px' }">
    <div
      ref="logoRef"
      class="brand-logo__lottie"
      :style="{ width: lottieSize + 'px', height: lottieSize + 'px' }"
      aria-label="AgenDo"
    ></div>
  </div>
</template>

<style scoped>
.brand-logo {
  position: relative;
  display: flex;
  flex-shrink: 0;
  align-items: center;
  justify-content: center;
}

.brand-logo__lottie {
  flex-shrink: 0;
}
</style>
