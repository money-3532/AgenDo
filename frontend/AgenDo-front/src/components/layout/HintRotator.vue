<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'

const props = defineProps({
  sentences: { type: Array, default: () => [] },
  interval: { type: Number, default: 6000 },
})

const index = ref(0)
let timer = null

const next = () => {
  if (props.sentences.length < 2) return
  index.value = (index.value + 1) % props.sentences.length
}

onMounted(() => {
  if (props.sentences.length < 2) return
  timer = window.setInterval(next, props.interval)
})

onBeforeUnmount(() => {
  if (timer) window.clearInterval(timer)
})
</script>

<template>
  <div v-if="sentences.length" class="hint-rotator" aria-live="polite">
    <Transition name="hint" mode="out-in">
      <p :key="index" class="hint-rotator__text">{{ sentences[index] }}</p>
    </Transition>
  </div>
</template>

<style scoped>
.hint-rotator {
  display: flex;
  align-items: center;
  height: 18px;
  overflow: hidden;
}

.hint-rotator__text {
  margin: 0;
  overflow: hidden;
  font-size: var(--font-size-12);
  color: var(--color-text-secondary);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.hint-enter-active,
.hint-leave-active {
  transition: opacity 0.45s ease, transform 0.45s ease;
}

.hint-enter-from {
  opacity: 0;
  transform: translateY(8px);
}

.hint-leave-to {
  opacity: 0;
  transform: translateY(-8px);
}
</style>
