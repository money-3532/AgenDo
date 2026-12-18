<script setup>
import { computed } from 'vue'
import DateField from '@/components/ui/DateField.vue'
import SelectField from '@/components/ui/SelectField.vue'
import TimeField from '@/components/ui/TimeField.vue'
import { useAiStore, formatFieldValue } from '@/stores/ai'

const props = defineProps({
  index: { type: Number, required: true },
  disabled: { type: Boolean, default: false },
  // 历史快照：传入候选数据后只读展示，不再读写 store
  candidate: { type: Object, default: null },
  readonly: { type: Boolean, default: false },
})

const ai = useAiStore()
const candidate = computed(() => props.candidate || ai.candidates[props.index])

const enums = {
  priority: [['NORMAL', '常规'], ['IMPORTANT', '重要'], ['URGENT', '紧急'], ['DEFERABLE', '可延后']],
  scope: [['THIS', '仅本次'], ['THIS_AND_FOLLOWING', '本次及以后'], ['ENTIRE_SERIES', '整个系列']],
  action: [['COMPLETE', '完成'], ['CANCEL', '取消'], ['REOPEN', '重开']],
}
const optionsFor = (field) => {
  if (field.key === 'action' && candidate.value?.action !== 'TODO_SET_STATE') return null
  return enums[field.key] || null
}
const selectOptionsFor = (field) => (optionsFor(field) || []).map(([value, label]) => ({ value, label }))
const isDate = (field) => ['date', 'deadline'].includes(field.key)
const isTime = (field) => ['startTime', 'endTime'].includes(field.key)
const isLong = (field) => ['description', 'body', 'changes'].includes(field.key)

const sourceLabel = computed(() => {
  const source = candidate.value?.source
  if (!source) return ''
  const parts = []
  if (source.page) parts.push(`第 ${source.page} 页`)
  if (source.paragraph) parts.push(`第 ${source.paragraph} 段`)
  if (source.row) parts.push(`第 ${source.row} 行`)
  if (source.column) parts.push(`第 ${source.column} 列`)
  if (source.excerpt) parts.push(source.excerpt)
  return parts.join(' · ')
})

const setSelected = (value) => {
  if (props.readonly) return
  ai.candidates[props.index].selected = value
}
</script>

<template>
  <article v-if="candidate" class="candidate" :class="{ 'candidate--off': !candidate.selected }">
    <header class="candidate__head">
      <label class="candidate__check">
        <input
          type="checkbox"
          :checked="candidate.selected"
          :disabled="disabled || readonly"
          @change="setSelected($event.target.checked)"
        />
        <span class="candidate__index">{{ index + 1 }}</span>
        <span class="candidate__label">{{ candidate.label }}</span>
      </label>
    </header>

    <p v-if="sourceLabel" class="candidate__source">来源：{{ sourceLabel }}</p>

    <div v-if="candidate.selected" class="candidate__fields">
      <label v-for="field in candidate.fields" :key="field.key" class="candidate__field">
        <span class="candidate__key">{{ field.label }}</span>
        <input
          v-if="field.kind === 'boolean'"
          v-model="field.value"
          type="checkbox"
          :disabled="disabled || readonly"
        />
        <SelectField
          v-else-if="optionsFor(field)"
          v-model="field.value"
          :options="selectOptionsFor(field)"
          :disabled="disabled || readonly"
          block
        />
        <div v-else-if="field.kind === 'json'" class="candidate__json">
          <div class="candidate__preview">{{ formatFieldValue(field) }}</div>
          <details v-if="!readonly" class="candidate__raw">
            <summary>原始数据</summary>
            <textarea v-model="field.value" rows="3" :disabled="disabled"></textarea>
          </details>
        </div>
        <textarea
          v-else-if="isLong(field)"
          v-model="field.value"
          rows="3"
          :disabled="disabled || readonly"
        ></textarea>
        <DateField v-else-if="isDate(field)" v-model="field.value" :disabled="disabled || readonly" block />
        <TimeField v-else-if="isTime(field)" v-model="field.value" :disabled="disabled || readonly" block />
        <input v-else v-model="field.value" type="text" :disabled="disabled || readonly" />
      </label>
    </div>
  </article>
</template>

<style scoped>
.candidate {
  display: flex;
  flex-direction: column;
  gap: var(--space-7);
  padding: var(--space-10);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-8);
}

.candidate--off {
  background: var(--color-bg-page);
}

.candidate__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-8);
}

.candidate__check {
  display: flex;
  align-items: center;
  gap: var(--space-6);
  min-width: 0;
}

.candidate__index {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 16px;
  height: 16px;
  flex-shrink: 0;
  border-radius: var(--radius-full);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-9);
  color: var(--color-ai-button-text);
}

.candidate__label {
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-primary);
}

.candidate__source {
  padding-left: var(--space-22);
  font-size: var(--font-size-9);
  line-height: 1.6;
  color: var(--color-text-muted);
}

.candidate__fields {
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
  padding-left: var(--space-22);
}

.candidate__field {
  display: grid;
  grid-template-columns: 82px minmax(0, 1fr);
  align-items: start;
  gap: var(--space-8);
}

.candidate__key {
  padding-top: var(--space-6);
  font-size: var(--font-size-10);
  color: var(--color-text-secondary);
}

.candidate__field input,
.candidate__field select,
.candidate__field textarea {
  width: 100%;
  min-width: 0;
  padding: var(--space-5) var(--space-8);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-6);
  background: var(--color-bg-input);
  font-size: var(--font-size-10);
  color: var(--color-text-primary);
}

.candidate__field input[type='checkbox'] {
  width: auto;
  margin-top: var(--space-7);
}

.candidate__field :deep(.select-field),
.candidate__field :deep(.date-field),
.candidate__field :deep(.time-field) {
  width: 100%;
  margin-left: 0;
}

.candidate__field :deep(.select-field__trigger),
.candidate__field :deep(.date-field__trigger),
.candidate__field :deep(.time-field__trigger) {
  height: 26px;
  padding: 0 var(--space-8);
  border-radius: var(--radius-6);
  font-size: var(--font-size-10);
}

.candidate__field :deep(.select-field__icon),
.candidate__field :deep(.date-field__icon),
.candidate__field :deep(.time-field__icon) {
  width: 11px;
  height: 11px;
}

.candidate__field textarea {
  resize: vertical;
  line-height: 1.6;
}

.candidate__json {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
}

.candidate__preview {
  width: 100%;
  min-width: 0;
  padding: var(--space-5) var(--space-8);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-6);
  background: var(--color-bg-input);
  font-size: var(--font-size-10);
  line-height: 1.6;
  color: var(--color-text-primary);
  white-space: pre-wrap;
  word-break: break-word;
}

.candidate__raw summary {
  font-size: var(--font-size-9);
  color: var(--color-text-muted);
  cursor: pointer;
  user-select: none;
}

.candidate__raw textarea {
  margin-top: var(--space-5);
}
</style>
