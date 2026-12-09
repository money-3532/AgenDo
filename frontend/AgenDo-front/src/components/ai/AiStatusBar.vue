<script setup>
import { computed } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'

const props = defineProps({
  phase: { type: String, default: null },
  doneCount: { type: Number, default: 0 },
  total: { type: Number, default: 0 },
  stopReason: { type: String, default: '' },
})

const meta = computed(() => ({
  DRAFT: { label: '草稿', tone: 'neutral', icon: 'pencil' },
  READY: { label: '待确认', tone: 'waiting', icon: 'alert-triangle' },
  RUNNING: { label: '执行中', tone: 'running', icon: 'hourglass' },
  RECONCILING: { label: '核实中', tone: 'checking', icon: 'refresh-cw' },
  FINISHED: { label: '已结束', tone: 'done', icon: 'check' },
}[props.phase] || { label: props.phase || '', tone: 'neutral', icon: 'dot' }))
</script>

<template>
  <div class="status" :class="`status--${meta.tone}`">
    <span class="status__pill">
      <AppIcon :name="meta.icon" :size="11" />
      {{ meta.label }}
    </span>
    <span class="status__progress">已完成 {{ doneCount }} / {{ total }} 步</span>
    <p v-if="stopReason" class="status__stop">{{ stopReason }}</p>
    <div class="status__track" aria-hidden="true">
      <span :style="{ width: total ? `${Math.round((doneCount / total) * 100)}%` : '0%' }"></span>
    </div>
  </div>
</template>

<style scoped>
.status {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-8);
}

.status__pill {
  display: inline-flex;
  align-items: center;
  gap: var(--space-4);
  padding: var(--space-3) var(--space-8);
  border-radius: var(--radius-4);
  font-size: var(--font-size-10);
  background: var(--color-tag-neutral-bg);
  color: var(--color-tag-neutral-text);
}

.status--waiting .status__pill {
  background: var(--color-tag-amber-bg);
  color: var(--color-tag-amber-text);
}

.status--running .status__pill,
.status--checking .status__pill {
  background: var(--color-tag-blue-bg);
  color: var(--color-tag-blue-text);
}

.status--done .status__pill {
  background: var(--color-tag-green-bg);
  color: var(--color-tag-green-text);
}

.status__progress {
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.status__stop {
  width: 100%;
  font-size: var(--font-size-10);
  line-height: 1.6;
  color: var(--color-danger-text);
}

.status__track {
  width: 100%;
  height: 3px;
  border-radius: var(--radius-full);
  background: var(--color-progress-track);
  overflow: hidden;
}

.status__track span {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--color-progress-fill);
  transition: width 0.24s ease;
}

.status--done .status__track span {
  background: var(--color-tag-green-text);
}
</style>
