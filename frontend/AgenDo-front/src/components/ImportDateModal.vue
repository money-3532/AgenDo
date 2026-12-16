<script setup>
import { ref, watch } from 'vue'
import AppModal from '@/components/ui/AppModal.vue'
import DateField from '@/components/ui/DateField.vue'
import { createEntry } from '@/api/entries'
import { TODAY_KEY } from '@/utils/date'

const props = defineProps({ visible: Boolean, entry: Object })
const emit = defineEmits(['close', 'saved'])
const date = ref(TODAY_KEY)
const rows = ref([])
const busy = ref(false)
watch(() => props.visible, (visible) => {
  if (!visible) return
  date.value = TODAY_KEY
  rows.value = []
})
function addDate() {
  if (!date.value || rows.value.some(row => row.date === date.value)) return
  rows.value.push({ date: date.value, title: props.entry.title, key: crypto.randomUUID() })
}
async function save() {
  if (busy.value || !props.entry) return
  if (!rows.value.length) addDate()
  busy.value = true
  const [type, id] = props.entry.id.split(':')
  let saved = false
  try {
    for (const row of rows.value) {
      if (row.saved) continue
      const title = row.sentTitle ?? row.title.trim()
      if (!title) {
        row.error = '请填写日程标题'
        continue
      }
      row.sentTitle = title
      row.error = ''
      try {
        await createEntry({
          type: 'event', title, key: row.key, links: [{ type: type === 'todo' ? 'TODO' : 'NOTE', id }],
          detail: { start_at: row.date, is_all_day: true, recurrence: null, reminder: { type: 'NONE' } },
        })
        row.saved = true
        saved = true
      } catch (error) {
        row.error = error.message
        if (error.status && error.status < 500 && error.code !== 'RESULT_PENDING') {
          row.sentTitle = undefined
          row.key = crypto.randomUUID()
        }
        if (error.status === 401) break
      }
    }
  } finally {
    if (saved) emit('saved')
    busy.value = false
  }
}
</script>

<template>
  <AppModal v-if="visible" title="安排到日历" width="420px" @close="!busy && $emit('close')">
    <div class="importer">
      <p class="importer__title">{{ entry?.title }}</p>
      <div class="importer__row">
        <DateField v-model="date" class="importer__date-field" :disabled="busy" placeholder="选择安排日期" block />
        <button class="button button--ghost" type="button" :disabled="busy || !date" @click="addDate">添加日期</button>
      </div>
      <div v-for="row in rows" :key="row.date">
        <div class="importer__row">
          <span>{{ row.date }}</span>
          <input v-model="row.title" class="importer__date" type="text" aria-label="日程标题" maxlength="200" :disabled="busy || !!row.sentTitle" />
          <span v-if="row.saved">已安排</span>
          <button v-else-if="!row.sentTitle" class="button button--ghost" type="button" :disabled="busy" @click="rows = rows.filter(item => item !== row)">移除</button>
        </div>
        <p v-if="row.error" role="alert">{{ row.error }}</p>
      </div>
    </div>
    <template #footer>
      <button class="button button--ghost" type="button" :disabled="busy" @click="$emit('close')">关闭</button>
      <button class="button button--primary" type="button" :disabled="busy || rows.length > 0 && rows.every(row => row.saved)" @click="save">安排到日历</button>
    </template>
  </AppModal>
</template>

<style scoped>
.importer {
  display: flex;
  flex-direction: column;
  gap: var(--space-12);
}

.importer__title {
  margin: 0;
  font-size: var(--font-size-13);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-primary);
}

.importer__row {
  display: flex;
  align-items: center;
  gap: var(--space-8);
}

.importer__label {
  font-size: var(--font-size-12);
  color: var(--color-text-secondary);
}

.importer__date {
  flex: 1;
  height: 32px;
  padding: 0 var(--space-10);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-8);
  background: var(--color-bg-input);
  font-size: var(--font-size-12);
  color: var(--color-text-primary);
  color-scheme: light;
}

.importer__date:focus {
  outline: none;
  border-color: var(--color-border-selected);
}

.importer__date-field {
  flex: 1;
  min-width: 0;
}

.importer__date-field :deep(.date-field__trigger) {
  width: 100%;
  height: 32px;
  border-radius: var(--radius-8);
  font-size: var(--font-size-12);
}

.importer__existing {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-6);
  padding-top: var(--space-8);
  border-top: 1px solid var(--color-border);
}

.importer__existing-label {
  font-size: var(--font-size-11);
  color: var(--color-text-muted);
}

.importer__chip {
  display: inline-flex;
  align-items: center;
  gap: var(--space-4);
  padding: 2px 6px 2px 8px;
  border-radius: 999px;
  background: var(--color-nav-active-bg);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.importer__chip-x {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 14px;
  height: 14px;
  border-radius: 50%;
  color: var(--color-text-muted);
}

.importer__chip-x:hover {
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}

.button {
  height: 32px;
  padding: 0 var(--space-14);
  border-radius: var(--radius-7);
  font-size: var(--font-size-12);
}

.button--ghost {
  background: var(--color-view-switch-bg);
  color: var(--color-text-secondary);
}

.button--ghost:hover {
  color: var(--color-text-primary);
}

.button--primary {
  background: var(--color-brand);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}

.button--primary:hover:not(:disabled) {
  background: var(--color-brand-hover);
}

.button--primary:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
</style>
