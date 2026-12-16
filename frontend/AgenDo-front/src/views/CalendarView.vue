<script setup>
import { nextTick, onMounted } from 'vue'
import { useCalendarStore } from '@/stores/calendar'
import { useWorkspaceStore } from '@/stores/workspace'
import AppLayout from '@/components/layout/AppLayout.vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import CalendarToolbar from '@/components/calendar/CalendarToolbar.vue'
import OverviewBar from '@/components/calendar/OverviewBar.vue'
import MonthGrid from '@/components/calendar/MonthGrid.vue'
import TimeGridView from '@/components/calendar/TimeGridView.vue'

const store = useCalendarStore()
const ws = useWorkspaceStore()

onMounted(() => store.load())

/** 勾选日历中的待办后同步工作区与日历副本，避免两处状态不一致 */
const handleToggleTodo = async (id) => {
  await ws.toggleTodo(id)
  const entry = store.entries.find((item) => item.id === id)
  const todo = ws.todos.find((item) => item.id === id)
  if (entry && todo) entry.completion_status = todo.completion_status
}

const handleTimedAdd = ({ dateKey, hour }) => {
  store.openDraft({ dateKey, hour })
}

let monthSwitching = false
const prefersReducedMotion = () => window.matchMedia?.('(prefers-reduced-motion: reduce)').matches

/** 月视图翻月：当前页面缩小上滑离场，新月份从下方滑入；周/日视图直接翻页 */
const shiftMonth = async (direction) => {
  if (store.view !== 'month') {
    await store.shift(direction)
    return
  }
  if (monthSwitching) return
  monthSwitching = true
  const root = document.documentElement
  root.dataset.monthShift = direction > 0 ? 'next' : 'prev'
  try {
    if (!document.startViewTransition || prefersReducedMotion()) {
      await store.shiftMonth(direction)
      return
    }
    const transition = document.startViewTransition(async () => {
      await store.shiftMonth(direction)
      await nextTick()
    })
    await transition.finished.catch(() => {})
  } finally {
    delete root.dataset.monthShift
    monthSwitching = false
  }
}
</script>

<template>
  <AppLayout>
    <div class="calendar-stage">
      <div class="calendar-page">
        <CalendarToolbar
          :label="store.viewLabel"
          :view="store.view"
          @prev="shiftMonth(-1)"
          @next="shiftMonth(1)"
          @today="store.goToday"
          @set-view="store.setView"
          @new-entry="store.openDraft()"
        />

        <div v-if="store.error" class="calendar-error" role="alert">
          <AppIcon name="alert-triangle" :size="14" />
          <span class="calendar-error__text">{{ store.error }}</span>
          <button
            class="calendar-error__retry"
            type="button"
            :disabled="store.loading"
            @click="store.load()"
          >
            {{ store.loading ? '重试中…' : '重试' }}
          </button>
        </div>

        <OverviewBar v-if="store.view !== 'week'" :overview="store.overview" />

        <MonthGrid
          v-if="store.view === 'month'"
          :cells="store.cells"
          :entries-by-date="store.entriesByDate"
          :details="store.details"
          :loading="store.loading"
          @select="store.openEntry"
          @add="(dateKey) => store.openDraft({ dateKey })"
          @hover="store.showHoverPreview"
          @leave="store.scheduleHideHoverPreview"
          @toggle-todo="handleToggleTodo"
          @shift-month="shiftMonth"
        />

        <footer v-if="store.view === 'month'" class="calendar-legend">
          <span class="calendar-legend__item"><i class="calendar-legend__dot calendar-legend__dot--event"></i>日程</span>
          <span class="calendar-legend__item"><i class="calendar-legend__dot calendar-legend__dot--todo"></i>待办</span>
          <span class="calendar-legend__item"><i class="calendar-legend__dot calendar-legend__dot--note"></i>备忘</span>
          <span class="calendar-legend__spacer" aria-hidden="true"></span>
          <span class="calendar-legend__sync">
            <AppIcon name="refresh-cw" :size="11" />
            所有更改已同步 · 刚刚
          </span>
        </footer>

        <TimeGridView
          v-if="store.view === 'day' || store.view === 'week'"
          :days="store.visibleDays"
          :entries-by-date="store.entriesByDate"
          :details="store.details"
          :variant="store.view"
          @select="store.openEntry"
          @hover="store.showHoverPreview"
          @leave="store.scheduleHideHoverPreview"
          @add="handleTimedAdd"
          @toggle-todo="handleToggleTodo"
        />
      </div>
    </div>
  </AppLayout>
</template>

<style scoped>
.calendar-stage {
  display: flex;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}

.calendar-page {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: var(--space-16);
  min-height: 0;
  background: var(--color-bg-page);
  view-transition-name: month-page;
}

.calendar-error {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  gap: var(--space-8);
  padding: var(--space-8) var(--space-12);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-8);
  background: var(--color-chip-neutral-bg);
  color: var(--color-danger-text);
  font-size: var(--font-size-12);
}

.calendar-error__text {
  flex: 1;
  min-width: 0;
}

.calendar-error__retry {
  flex-shrink: 0;
  padding: var(--space-3) var(--space-10);
  border: 1px solid currentColor;
  border-radius: var(--radius-6);
  background: transparent;
  color: inherit;
  font-size: var(--font-size-12);
  cursor: pointer;
}

.calendar-error__retry:hover:not(:disabled) {
  background: var(--color-mask);
}

.calendar-error__retry:disabled {
  opacity: 0.6;
  cursor: default;
}

.calendar-legend {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  gap: var(--space-16);
  height: 16px;
  padding: 0 var(--space-4);
  font-size: var(--font-size-10);
  color: var(--color-text-secondary);
}

.calendar-legend__item {
  display: flex;
  align-items: center;
  gap: var(--space-5);
}

.calendar-legend__dot {
  width: 6px;
  height: 6px;
  border-radius: var(--radius-full);
}

.calendar-legend__dot--event {
  background: var(--color-text-link);
}

.calendar-legend__dot--todo {
  background: var(--color-tag-green-text);
}

.calendar-legend__dot--note {
  background: var(--color-tag-amber-text);
}

.calendar-legend__spacer {
  flex: 1;
}

.calendar-legend__sync {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  color: var(--color-text-muted);
}
</style>

<style>
/* 月视图翻页转场：当前页缩小上滑离场，新月份从下方滑入（View Transitions 伪元素在组件作用域外） */
::view-transition-group(month-page) {
  animation-duration: 700ms;
}

::view-transition-old(month-page),
::view-transition-new(month-page) {
  overflow: hidden;
  border-radius: 16px;
  animation-duration: 700ms;
  animation-timing-function: cubic-bezier(0.22, 0.61, 0.36, 1);
  animation-fill-mode: both;
}

html[data-month-shift='next']::view-transition-old(month-page) {
  animation-name: month-page-out-up;
}

html[data-month-shift='next']::view-transition-new(month-page) {
  animation-name: month-page-in-bottom;
}

html[data-month-shift='prev']::view-transition-old(month-page) {
  animation-name: month-page-out-down;
}

html[data-month-shift='prev']::view-transition-new(month-page) {
  animation-name: month-page-in-top;
}

@keyframes month-page-out-up {
  to {
    opacity: 0;
    transform: translateY(-100%) scale(0.9);
  }
}

@keyframes month-page-in-bottom {
  from {
    opacity: 0;
    transform: translateY(100%) scale(0.9);
  }
}

@keyframes month-page-out-down {
  to {
    opacity: 0;
    transform: translateY(100%) scale(0.9);
  }
}

@keyframes month-page-in-top {
  from {
    opacity: 0;
    transform: translateY(-100%) scale(0.9);
  }
}
</style>
