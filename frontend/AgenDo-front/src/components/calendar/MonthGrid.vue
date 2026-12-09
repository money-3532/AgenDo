<script setup>
import DayCell from './DayCell.vue'
import { onBeforeUnmount } from 'vue'
import { WEEKDAY_LABELS } from '@/utils/date'

defineProps({
  cells: { type: Array, default: () => [] },
  entriesByDate: { type: Object, default: () => ({}) },
  details: { type: Object, default: () => ({}) },
  loading: { type: Boolean, default: false },
})
const emit = defineEmits(['select', 'add', 'hover', 'leave', 'toggle-todo', 'shift-month'])

/** 滚轮翻月：格内条目可滚动时优先滚条目；一次连续滚动手势只翻一页，惯性不会连翻 */
const WHEEL_THRESHOLD = 48
const WHEEL_IDLE = 260
let accumulated = 0
let idleTimer = 0
let ready = true

const onWheel = (event) => {
  if (Math.abs(event.deltaY) <= Math.abs(event.deltaX)) return
  // 与 DayCell 的格内滚动规则保持一致：整格有可滚条目时交给格子处理，不翻月
  const cell = event.target instanceof Element ? event.target.closest('.day-cell') : null
  const items = cell?.querySelector('.day-cell__items')
  if (items && items.scrollHeight > items.clientHeight) return

  event.preventDefault()
  accumulated += event.deltaY * (event.deltaMode === 1 ? 16 : 1)
  if (ready && Math.abs(accumulated) >= WHEEL_THRESHOLD) {
    ready = false
    emit('shift-month', accumulated > 0 ? 1 : -1)
    accumulated = 0
  }
  clearTimeout(idleTimer)
  idleTimer = setTimeout(() => {
    ready = true
    accumulated = 0
  }, WHEEL_IDLE)
}

onBeforeUnmount(() => clearTimeout(idleTimer))
</script>

<template>
  <section class="month-grid" :class="{ 'month-grid--loading': loading }" @wheel="onWheel">
    <header class="month-grid__weekdays">
      <span v-for="label in WEEKDAY_LABELS" :key="label" class="month-grid__weekday">{{ label }}</span>
    </header>
    <div class="month-grid__body">
      <DayCell
        v-for="cell in cells"
        :key="cell.key"
        :cell="cell"
        :entries="entriesByDate[cell.key] || []"
        :details="details"
        @select="$emit('select', $event)"
        @add="$emit('add', $event)"
        @hover="(entry, event) => $emit('hover', entry, event)"
        @leave="$emit('leave')"
        @toggle-todo="$emit('toggle-todo', $event)"
      />
    </div>
  </section>
</template>

<style scoped>
.month-grid {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-12);
  background: var(--color-bg-card);
}

.month-grid--loading {
  opacity: 0.6;
}

.month-grid__weekdays {
  display: grid;
  grid-template-columns: repeat(7, minmax(0, 1fr));
  flex-shrink: 0;
  height: var(--weekday-height);
  border-bottom: 1px solid var(--color-border);
  background: var(--color-bg-card);
}

.month-grid__weekday {
  display: flex;
  align-items: center;
  padding-left: var(--space-14);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.month-grid__body {
  display: grid;
  grid-template-columns: repeat(7, minmax(0, 1fr));
  grid-auto-rows: minmax(0, 1fr);
  flex: 1;
  gap: 1px;
  min-height: 0;
  background: var(--color-border);
}
</style>
