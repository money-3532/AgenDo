<script setup>
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'

const props = defineProps({
  modelValue: { type: [String, Number], default: '' },
  options: { type: Array, default: () => [] },
  disabled: Boolean,
  block: Boolean,
})
const emit = defineEmits(['update:modelValue', 'change'])

const open = ref(false)
const trigger = ref(null)
const panel = ref(null)
const position = ref({ top: 0, left: 0 })

const current = computed(() => props.options.find(option => option.value === props.modelValue) || props.options[0])

function place() {
  const el = trigger.value
  if (!el) return
  const rect = el.getBoundingClientRect()
  const width = panel.value?.offsetWidth || 140
  const height = panel.value?.offsetHeight || 160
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
  open.value = true
  nextTick(place)
}

function pick(option) {
  if (option.disabled) return
  emit('update:modelValue', option.value)
  emit('change', option.value)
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
  <div class="select-field" :class="{ 'select-field--block': block }">
    <button
      ref="trigger"
      class="select-field__trigger"
      type="button"
      aria-haspopup="listbox"
      :aria-expanded="open"
      :disabled="disabled"
      @click="toggle"
    >
      <span class="select-field__value">{{ current?.label ?? '请选择' }}</span>
      <AppIcon class="select-field__icon" name="chevron-down" :size="13" />
    </button>

    <Teleport to="body">
      <div
        v-if="open"
        ref="panel"
        class="select-panel"
        role="listbox"
        :style="{ top: `${position.top}px`, left: `${position.left}px` }"
      >
        <button
          v-for="option in options"
          :key="String(option.value)"
          class="select-panel__item"
          :class="{
            'select-panel__item--active': option.value === modelValue,
            'select-panel__item--disabled': option.disabled,
          }"
          type="button"
          role="option"
          :aria-selected="option.value === modelValue"
          @click="pick(option)"
        >
          <span class="select-panel__item-text">{{ option.label }}</span>
          <AppIcon v-if="option.value === modelValue" name="check" :size="12" />
        </button>
      </div>
    </Teleport>
  </div>
</template>

<style scoped>
.select-field {
  display: flex;
  margin-left: auto;
}

.select-field--block {
  width: 100%;
}

.select-field--block .select-field__trigger {
  width: 100%;
}

.select-field__trigger {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-8);
  min-width: 120px;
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

.select-field__trigger:hover:not(:disabled) {
  border-color: var(--color-border-selected);
  background: var(--color-bg-card);
}

.select-field__trigger:focus-visible {
  outline: none;
  border-color: var(--color-brand);
  background: var(--color-bg-card);
}

.select-field__trigger:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.select-field__value {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.select-field__icon {
  flex-shrink: 0;
  color: var(--color-text-muted);
  transition: color 0.15s, transform 0.15s;
}

.select-field__trigger:hover:not(:disabled) .select-field__icon,
.select-field__trigger[aria-expanded='true'] .select-field__icon {
  color: var(--color-brand);
}

.select-field__trigger[aria-expanded='true'] .select-field__icon {
  transform: rotate(180deg);
}

.select-panel {
  position: fixed;
  z-index: 80;
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  min-width: 140px;
  max-width: 240px;
  max-height: 244px;
  padding: var(--space-6);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-12);
  background: var(--color-bg-card);
  box-shadow: var(--shadow-hover);
  overflow-y: auto;
  scrollbar-width: thin;
  animation: select-panel-in 0.12s ease-out;
}

@keyframes select-panel-in {
  from {
    opacity: 0;
    transform: translateY(-4px);
  }
}

.select-panel__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-10);
  height: 28px;
  flex-shrink: 0;
  padding: 0 var(--space-10);
  border-radius: var(--radius-6);
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  text-align: left;
  white-space: nowrap;
  cursor: pointer;
  transition: background 0.12s, color 0.12s;
}

.select-panel__item:hover {
  background: var(--color-bg-active);
  color: var(--color-text-strong);
}

.select-panel__item--active,
.select-panel__item--active:hover {
  background: var(--color-brand);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}

.select-panel__item--disabled {
  cursor: not-allowed;
  opacity: 0.5;
}

.select-panel__item-text {
  overflow: hidden;
  text-overflow: ellipsis;
}
</style>
