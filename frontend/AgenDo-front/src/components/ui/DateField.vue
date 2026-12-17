<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import { TODAY_KEY, buildMonthCells, parseDateKey } from '@/utils/date'

const props = defineProps({
  modelValue: { type: String, default: '' },
  placeholder: { type: String, default: '选择日期' },
  min: { type: String, default: '' },
  disabled: Boolean,
  block: Boolean,
})
const emit = defineEmits(['update:modelValue'])

const weekdays = ['一', '二', '三', '四', '五', '六', '日']
const open = ref(false)
const trigger = ref(null)
const panel = ref(null)
const position = ref({ top: 0, left: 0 })
const cursor = ref({ year: 0, month: 0 })

const display = computed(() => (props.modelValue ? props.modelValue.replaceAll('-', '/') : props.placeholder))
// cursor.month 为 0-indexed（与 getMonth()/shiftMonth 自洽），buildMonthCells 约定 1-indexed，调用时 +1
const cells = computed(() => buildMonthCells({ year: cursor.value.year, month: cursor.value.month + 1, rows: 6 }))
const monthLabel = computed(() => `${cursor.value.year}年${cursor.value.month + 1}月`)

function syncCursor() {
  const base = parseDateKey(props.modelValue || TODAY_KEY)
  cursor.value = { year: base.getFullYear(), month: base.getMonth() }
}

function place() {
  const el = trigger.value
  if (!el) return
  const rect = el.getBoundingClientRect()
  const width = panel.value?.offsetWidth || 252
  const height = panel.value?.offsetHeight || 318
  const left = Math.min(Math.max(8, rect.right - width), window.innerWidth - width - 8)
  const below = rect.bottom + 6
  const top = below + height > window.innerHeight - 8 ? Math.max(8, rect.top - height - 6) : below
  position.value = { top, left }
}

function close() {
  open.value = false
}

function toggle() {
  if (props.disabled) return
  if (open.value) return close()
  syncCursor()
  open.value = true
  nextTick(place)
}

function pick(key) {
  if (props.min && key < props.min) return
  emit('update:modelValue', key)
  close()
  trigger.value?.focus()
}

function shiftMonth(delta) {
  const next = new Date(cursor.value.year, cursor.value.month + delta, 1)
  cursor.value = { year: next.getFullYear(), month: next.getMonth() }
}

/** 滚轮切换月份：一次连续滚动手势只翻一页，避免惯性连翻（与日历主视图 MonthGrid 行为一致） */
const WHEEL_THRESHOLD = 48
const WHEEL_IDLE = 260
let wheelAccum = 0
let wheelIdleTimer = 0
let wheelReady = true

function onPanelWheel(event) {
  if (Math.abs(event.deltaY) <= Math.abs(event.deltaX)) return
  // 阻止默认滚动，避免触发 window scroll 关闭面板
  event.preventDefault()
  wheelAccum += event.deltaY * (event.deltaMode === 1 ? 16 : 1)
  if (wheelReady && Math.abs(wheelAccum) >= WHEEL_THRESHOLD) {
    wheelReady = false
    shiftMonth(wheelAccum > 0 ? 1 : -1)
    wheelAccum = 0
  }
  clearTimeout(wheelIdleTimer)
  wheelIdleTimer = setTimeout(() => {
    wheelReady = true
    wheelAccum = 0
  }, WHEEL_IDLE)
}

function onPointerDown(event) {
  if (panel.value?.contains(event.target) || trigger.value?.contains(event.target)) return
  close()
}

function onKeydown(event) {
  if (event.key === 'Escape') close()
}

function onScroll(event) {
  if (panel.value?.contains(event.target)) return
  close()
}

function bind(on) {
  const method = on ? 'addEventListener' : 'removeEventListener'
  document[method]('mousedown', onPointerDown, true)
  document[method]('keydown', onKeydown)
  window[method]('resize', close)
  window[method]('scroll', onScroll, true)
}

watch(open, value => bind(value))
watch(() => props.disabled, value => value && close())
onBeforeUnmount(() => {
  bind(false)
  clearTimeout(wheelIdleTimer)
})
</script>

<template>
  <div class="date-field" :class="{ 'date-field--block': block }">
    <button
      ref="trigger"
      class="date-field__trigger"
      type="button"
      aria-haspopup="dialog"
      :aria-expanded="open"
      :disabled="disabled"
      :title="display"
      @click="toggle"
    >
      <span class="date-field__value">{{ display }}</span>
      <AppIcon class="date-field__icon" name="calendar" :size="13" />
    </button>

    <Teleport to="body">
      <div
        v-if="open"
        ref="panel"
        class="date-panel"
        role="dialog"
        aria-label="选择日期"
        :style="{ top: `${position.top}px`, left: `${position.left}px` }"
        @wheel="onPanelWheel"
      >
        <div class="date-panel__head">
          <span class="date-panel__month">{{ monthLabel }}</span>
          <div class="date-panel__nav">
            <button type="button" aria-label="上个月" @click="shiftMonth(-1)">
              <AppIcon name="chevron-left" :size="13" />
            </button>
            <button type="button" aria-label="下个月" @click="shiftMonth(1)">
              <AppIcon name="chevron-right" :size="13" />
            </button>
          </div>
        </div>

        <div class="date-panel__weekdays">
          <span v-for="day in weekdays" :key="day">{{ day }}</span>
        </div>

        <div class="date-panel__grid">
          <button
            v-for="cell in cells"
            :key="cell.key"
            class="date-panel__day"
            :class="{
              'date-panel__day--outside': cell.isOutside,
              'date-panel__day--today': cell.isToday,
              'date-panel__day--selected': cell.key === modelValue,
              'date-panel__day--disabled': min && cell.key < min,
            }"
            type="button"
            :disabled="Boolean(min && cell.key < min)"
            @click="pick(cell.key)"
          >
            {{ cell.day }}
          </button>
        </div>

        <div class="date-panel__foot">
          <button class="date-panel__today" type="button" @click="pick(TODAY_KEY)">今天</button>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.date-field {
  display: flex;
  margin-left: auto;
}

.date-field--block {
  width: 100%;
}

.date-field--block .date-field__trigger {
  width: 100%;
}

.date-field__trigger {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-8);
  min-width: 108px;
  height: 30px;
  padding: 0 var(--space-8) 0 var(--space-10);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-7);
  background: var(--color-bg-input);
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}

.date-field__trigger:hover:not(:disabled) {
  border-color: var(--color-border-selected);
  background: var(--color-bg-card);
}

.date-field__trigger:focus-visible {
  outline: none;
  border-color: var(--color-brand);
  background: var(--color-bg-card);
}

.date-field__trigger:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.date-field__value {
  font-variant-numeric: tabular-nums;
  letter-spacing: 0.2px;
}

.date-field__icon {
  flex-shrink: 0;
  color: var(--color-text-muted);
}

.date-field__trigger:hover:not(:disabled) .date-field__icon {
  color: var(--color-brand);
}

.date-panel {
  position: fixed;
  z-index: 80;
  width: 252px;
  padding: var(--space-10) var(--space-12) var(--space-8);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-12);
  background: var(--color-bg-card);
  box-shadow: var(--shadow-hover);
  animation: date-panel-in 0.12s ease-out;
}

@keyframes date-panel-in {
  from {
    opacity: 0;
    transform: translateY(-4px);
  }
}

.date-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: var(--space-6);
}

.date-panel__month {
  font-size: var(--font-size-12);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-primary);
}

.date-panel__nav {
  display: flex;
  gap: var(--space-2);
}

.date-panel__nav button {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: var(--radius-6);
  color: var(--color-text-secondary);
}

.date-panel__nav button:hover {
  background: var(--color-bg-active);
  color: var(--color-text-primary);
}

.date-panel__weekdays {
  display: grid;
  grid-template-columns: repeat(7, 1fr);
  padding-bottom: var(--space-4);
  border-bottom: 1px solid var(--color-border);
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
  text-align: center;
}

.date-panel__weekdays span {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 24px;
}

.date-panel__grid {
  display: grid;
  grid-template-columns: repeat(7, 1fr);
  gap: var(--space-2);
  padding: var(--space-6) 0;
}

.date-panel__day {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 28px;
  border-radius: var(--radius-7);
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  font-variant-numeric: tabular-nums;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}

.date-panel__day:hover {
  background: var(--color-bg-active);
  color: var(--color-text-strong);
}

.date-panel__day--outside {
  color: var(--color-text-muted);
}

.date-panel__day--disabled,
.date-panel__day--disabled:hover {
  background: none;
  color: var(--color-text-muted);
  opacity: 0.45;
  cursor: not-allowed;
}

.date-panel__day--today {
  box-shadow: inset 0 0 0 1px var(--color-border-today);
  color: var(--color-text-strong);
}

.date-panel__day--selected,
.date-panel__day--selected:hover {
  background: var(--color-brand);
  box-shadow: none;
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}

.date-panel__foot {
  display: flex;
  justify-content: flex-end;
  padding-top: var(--space-6);
  border-top: 1px solid var(--color-border);
}

.date-panel__today {
  height: 24px;
  padding: 0 var(--space-12);
  border-radius: var(--radius-full);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-10);
  font-weight: var(--font-weight-medium);
  color: var(--color-ai-button-text);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.date-panel__today:hover {
  background: var(--color-brand);
  color: var(--color-text-inverse);
}
</style>
