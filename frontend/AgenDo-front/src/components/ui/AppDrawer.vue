<script setup>
import { onBeforeUnmount, onMounted } from 'vue'
import AppIcon from './AppIcon.vue'

defineProps({
  title: { type: String, default: '' },
  subtitle: { type: String, default: '' },
  width: { type: String, default: '640px' },
  showClose: { type: Boolean, default: true },
})
const emit = defineEmits(['close'])

const onKeydown = (event) => {
  if (event.key === 'Escape') emit('close')
}

onMounted(() => document.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => document.removeEventListener('keydown', onKeydown))
</script>

<template>
  <div class="drawer-root" role="dialog" aria-modal="true" :aria-label="title">
    <div class="drawer-root__mask" @click="$emit('close')"></div>

    <aside class="drawer" :style="{ width }">
      <header class="drawer__head">
        <div class="drawer__heading">
          <h2 class="drawer__title">{{ title }}</h2>
          <p v-if="subtitle" class="drawer__subtitle">{{ subtitle }}</p>
        </div>
        <button v-if="showClose" class="drawer__close" type="button" aria-label="关闭" @click="$emit('close')">
          <AppIcon name="x" :size="16" />
        </button>
      </header>

      <div class="drawer__body">
        <slot />
      </div>

      <footer v-if="$slots.footer" class="drawer__foot">
        <slot name="footer" />
      </footer>
    </aside>
  </div>
</template>

<style scoped>
.drawer-root {
  position: fixed;
  inset: 0;
  z-index: 60;
}

.drawer-root__mask {
  position: absolute;
  inset: 0;
  background: var(--color-mask);
}

.drawer {
  position: absolute;
  top: 0;
  right: 0;
  display: flex;
  flex-direction: column;
  height: 100%;
  max-width: 100vw;
  background: var(--color-bg-card);
  box-shadow: var(--shadow-drawer);
}

.drawer__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-shrink: 0;
  gap: var(--space-16);
  padding: var(--space-20) var(--space-20) var(--space-14);
}

.drawer__heading {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  min-width: 0;
}

.drawer__title {
  margin: 0;
  font-size: var(--font-size-15);
  font-weight: var(--font-weight-bold);
  color: var(--color-text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.drawer__subtitle {
  margin: 0;
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.drawer__close {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: var(--radius-6);
  color: var(--color-text-secondary);
  transition: background 0.15s, color 0.15s;
}

.drawer__close:hover {
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}

.drawer__body {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  padding: 0 var(--space-20) var(--space-20);
  overflow: hidden;
}

.drawer__foot {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-shrink: 0;
  gap: var(--space-10);
  padding: var(--space-14) var(--space-20);
  border-top: 1px solid var(--color-border);
}
</style>
