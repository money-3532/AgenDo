<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'

const props = defineProps({
  modelValue: { type: String, default: '09:00' },
  disabled: Boolean,
  block: Boolean,
})
const emit = defineEmits(['update:modelValue'])

const hours = Array.from({ length: 24 }, (_, index) => String(index).padStart(2, '0'))
const minutes = Array.from({ length: 60 }, (_, index) => String(index).padStart(2, '0'))

const open = ref(false)
const trigger = ref(null)
const panel = ref(null)
const hourList = ref(null)
const minuteList = ref(null)
const position = ref({ top: 0, left: 0 })

const value = computed(() => (/^\d{2}:\d{2}$/.test(props.modelValue) ? props.modelValue : '09:00'))
const hour = computed(() => value.value.slice(0, 2))
const minute = computed(() => value.value.slice(3, 5))

function place() {
  const el = trigger.value
  if (!el) return
  const rect = el.getBoundingClientRect()
  const width = panel.value?.offsetWidth || 168
  const height = panel.value?.offsetHeight || 220
  const left = Math.min(Math.max(8, rect.right - width), window.innerWidth - width - 8)
  const below = rect.bottom + 6
  const top = below + height > window.innerHeight - 8 ? Math.max(8, rect.top - height - 6) : below
  position.value = { top, left }
}

function align(list) {
  if (!list) return
  const active = list.querySelector('.time-panel__item--active')
  if (!active) return
  list.scrollTop = active.offsetTop - list.clientHeight / 2 + active.offsetHeight / 2
}

function close() {
  open.value = false
}

function toggle() {
  if (props.disabled) return
  if (open.value) return close()
  open.value = true
  nextTick(() => {
    place()
    align(hourList.value)
    align(minuteList.value)
  })
}

function pickHour(next) {
  emit('update:modelValue', `${next}:${minute.value}`)
}

function pickMinute(next) {
  emit('update:modelValue', `${hour.value}:${next}`)
  close()
  trigger.value?.focus()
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
onBeforeUnmount(() => bind(false))
</script>

<template>
  <div class="time-field" :class="{ 'time-field--block': block }">
    <button
      ref="trigger"
      class="time-field__trigger"
      type="button"
      aria-haspopup="dialog"
      :aria-expanded="open"
      :disabled="disabled"
      :title="value"
      @click="toggle"
    >
      <span class="time-field__value">{{ value }}</span>
      <AppIcon class="time-field__icon" name="clock" :size="13" />
    </button>

    <Teleport to="body">
      <div
        v-if="open"
        ref="panel"
        class="time-panel"
        role="dialog"
        aria-label="选择时间"
        :style="{ top: `${position.top}px`, left: `${position.left}px` }"
      >
        <div class="time-panel__head">
          <span>时</span>
          <span>分</span>
        </div>
        <div class="time-panel__body">
          <div ref="hourList" class="time-panel__col" role="listbox" aria-label="小时">
            <button
              v-for="item in hours"
              :key="item"
              class="time-panel__item"
              :class="{ 'time-panel__item--active': item === hour }"
              type="button"
              @click="pickHour(item)"
            >
              {{ item }}
            </button>
          </div>
          <div ref="minuteList" class="time-panel__col" role="listbox" aria-label="分钟">
            <button
              v-for="item in minutes"
              :key="item"
              class="time-panel__item"
              :class="{ 'time-panel__item--active': item === minute }"
              type="button"
              @click="pickMinute(item)"
            >
              {{ item }}
            </button>
          </div>
        </div>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.time-field {
  display: flex;
  margin-left: auto;
}

.time-field--block {
  width: 100%;
}

.time-field--block .time-field__trigger {
  width: 100%;
}

.time-field__trigger {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-8);
  min-width: 84px;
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

.time-field__trigger:hover:not(:disabled) {
  border-color: var(--color-border-selected);
  background: var(--color-bg-card);
}

.time-field__trigger:focus-visible {
  outline: none;
  border-color: var(--color-brand);
  background: var(--color-bg-card);
}

.time-field__trigger:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.time-field__value {
  font-variant-numeric: tabular-nums;
  letter-spacing: 0.2px;
}

.time-field__icon {
  flex-shrink: 0;
  color: var(--color-text-muted);
}

.time-field__trigger:hover:not(:disabled) .time-field__icon {
  color: var(--color-brand);
}

.time-panel {
  position: fixed;
  z-index: 80;
  width: 168px;
  padding: var(--space-10) var(--space-12) var(--space-10);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-12);
  background: var(--color-bg-card);
  box-shadow: var(--shadow-hover);
  animation: time-panel-in 0.12s ease-out;
}

@keyframes time-panel-in {
  from {
    opacity: 0;
    transform: translateY(-4px);
  }
}

.time-panel__head {
  display: grid;
  grid-template-columns: 1fr 1fr;
  padding-bottom: var(--space-4);
  margin-bottom: var(--space-4);
  border-bottom: 1px solid var(--color-border);
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
  text-align: center;
}

.time-panel__body {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: var(--space-6);
  height: 176px;
}

.time-panel__col {
  position: relative;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  padding-right: var(--space-2);
  overflow-y: auto;
  scrollbar-width: thin;
}

.time-panel__item {
  display: flex;
  align-items: center;
  justify-content: center;
  height: 26px;
  flex-shrink: 0;
  border-radius: var(--radius-6);
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  font-variant-numeric: tabular-nums;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}

.time-panel__item:hover {
  background: var(--color-bg-active);
  color: var(--color-text-strong);
}

.time-panel__item--active,
.time-panel__item--active:hover {
  background: var(--color-brand);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}
</style>
