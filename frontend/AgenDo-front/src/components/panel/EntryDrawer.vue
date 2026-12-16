<script setup>
import { computed, nextTick, reactive, ref, watch } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import DateField from '@/components/ui/DateField.vue'
import SelectField from '@/components/ui/SelectField.vue'
import TimeField from '@/components/ui/TimeField.vue'
import { checkEventConflicts, changeTodoState, readEntry } from '@/api/entries'
import { formatTime, TODAY_KEY } from '@/utils/date'
import { entryTypeLabel } from '@/utils/tags'

const props = defineProps({
  entry: { type: Object, default: null },
  loading: Boolean,
  saveEntry: { type: Function, required: true },
  deleteEntry: { type: Function, required: true },
})
const emit = defineEmits(['close', 'pick-related', 'pick-note', 'remove-related', 'open-related', 'state-changed'])
const draft = reactive({})
const descRef = ref(null)
const timeOpen = ref(true)
const busy = ref(false)
const error = ref('')
const stale = ref(false)
const conflict = ref('')
const checked = ref('')
const revision = ref()
const status = ref()
let creation
const weekdays = ['一', '二', '三', '四', '五', '六', '日']
const priorities = [
  { value: 'important', label: '重要' }, { value: 'urgent', label: '紧急' },
  { value: 'normal', label: '常规' }, { value: 'later', label: '可延后' },
]
const scopeOptions = [
  ['THIS', '仅本次'], ['THIS_AND_FOLLOWING', '本次及以后'], ['ENTIRE_SERIES', '整个系列'],
]
const deadlineOptions = [
  { value: 'NONE', label: '无截止' }, { value: 'DATE', label: '仅日期' }, { value: 'DATETIME', label: '精确时间' },
]
const todoReminderOptions = [
  { value: 'ENABLED', label: '启用' }, { value: 'PAUSED', label: '暂停' }, { value: 'CLOSED', label: '关闭' },
]
const scopeFieldOptions = [
  { value: '', label: '请选择', disabled: true },
  ...scopeOptions.map(([value, label]) => ({ value, label })),
]
const reminderDayOptions = [{ value: 0, label: '当天' }, { value: 1, label: '前一天' }]
const series = computed(() => props.entry?.id.startsWith('series:'))
const recurrenceOptions = computed(() => [
  ...(series.value ? [] : [{ value: 'NONE', label: '不重复' }]),
  { value: 'DAILY', label: '每天' }, { value: 'WEEKLY', label: '每周' }, { value: 'MONTHLY', label: '每月' },
])
const eventReminderOptions = computed(() => {
  if (draft.allDay) {
    return [{ value: 'NONE', label: '关闭' }, { value: 'ALL_DAY_AT_TIME', label: '指定时间' }]
  }
  return [
    { value: 'NONE', label: '关闭' },
    ...[5, 15, 30, 60].map(minutes => ({ value: String(minutes), label: `提前 ${minutes} 分钟` })),
    { value: 'BEFORE_DAYS', label: '提前一天' },
  ]
})
const isTodo = computed(() => props.entry?.type === 'todo')
const typeIcon = computed(() => isTodo.value ? 'square-check' : props.entry?.type === 'note' ? 'notebook-pen' : 'calendar')
const headTitle = computed(() => (props.entry?.id === 'draft' ? '新建' : '编辑') + entryTypeLabel(props.entry?.type))
const savedLabel = computed(() => props.entry?.updated_at ? '上次保存于 ' + formatTime(props.entry.updated_at) : '')
const relatedItems = computed(() => (props.entry?.related_refs ?? [])
  .filter(item => item.type !== props.entry?.type)
  .map(item => ({ ...item, refType: item.type })))
const statusLabel = computed(() => ({ COMPLETED: '已完成', CANCELED: '已取消', OVERDUE: '已逾期', OPEN: '待处理' })[status.value])
const resumeDate = computed({
  get: () => draft.resumeAt?.slice(0, 10) || '',
  set: (value) => { draft.resumeAt = `${value}T${draft.resumeAt?.slice(11, 16) || '09:00'}` },
})
const resumeTime = computed({
  get: () => draft.resumeAt?.slice(11, 16) || '09:00',
  set: (value) => { draft.resumeAt = `${draft.resumeAt?.slice(0, 10) || TODAY_KEY}T${value}` },
})
let originalRecurrence
let originalReminder
let originalResumeAt

watch(() => props.entry, (entry) => {
  if (!entry) return
  const detail = entry.detail || {}
  const reminder = detail.reminder
  const date = (detail.start_at || detail.due_at || TODAY_KEY).slice(0, 10)
  revision.value = entry.revision
  status.value = detail.display_status
  originalRecurrence = detail.recurrence
  originalReminder = reminder
  creation = undefined
  error.value = conflict.value = checked.value = ''
  stale.value = false
  busy.value = false
  Object.assign(draft, {
    title: entry.title, description: entry.description || detail.content_text || '',
    date, start: formatTime(detail.start_at || detail.due_at) || '09:00',
    end: formatTime(detail.end_at) || '10:00', allDay: Boolean(detail.is_all_day),
    deadline: detail.deadline?.type ?? (detail.due_at?.includes('T') ? 'DATETIME' : detail.due_at ? 'DATE' : 'NONE'),
    todoReminder: reminder?.mode ?? 'ENABLED', resumeAt: reminder?.resumeAt
      ? new Date(new Date(reminder.resumeAt).getTime() + 8 * 3600000).toISOString().slice(0, 16) : '',
    priority: detail.priority || 'normal', recurrence: detail.recurrence?.type ?? 'NONE',
    weekdays: [...(detail.recurrence?.weekdays || [])], monthDay: detail.recurrence?.dayOfMonth || Number(date.slice(-2)),
    eventReminder: reminder?.type === 'BEFORE_MINUTES' ? String(reminder.value)
      : reminder?.type ?? String(detail.reminder_minutes || 'NONE'),
    reminderDay: reminder?.daysBefore ?? 0, reminderTime: reminder?.reminderTime ?? '09:00',
    scope: '',
  })
  originalResumeAt = draft.resumeAt
  nextTick(() => {
    if (descRef.value) descRef.value.innerHTML = draft.description
  })
}, { immediate: true })

function applyFormat(command) {
  descRef.value?.focus()
  document.execCommand(command, false, null)
}

function clock(date, time) { return date + 'T' + time + ':00+08:00' }

function setRecurrenceDefaults() {
  if (draft.recurrence === 'WEEKLY' && !draft.weekdays.length && draft.date) {
    const weekday = new Date(draft.date + 'T00:00:00Z').getUTCDay()
    draft.weekdays = [weekday || 7]
  }
}

function fields() {
  if (isTodo.value) {
    if (draft.deadline !== 'NONE' && (!draft.date || draft.deadline === 'DATETIME' && !draft.start)) throw new Error('请填写完整的截止日期和时间')
    const due_at = draft.deadline === 'NONE' ? null : draft.deadline === 'DATE' ? draft.date : clock(draft.date, draft.start)
    const reminder = { mode: draft.todoReminder }
    if (reminder.mode === 'PAUSED') {
      const time = new Date(draft.resumeAt + ':00+08:00')
      if (!(time > new Date())) {
        if (originalReminder?.mode === 'PAUSED' && draft.resumeAt === originalResumeAt) {
          return { due_at, priority: draft.priority }
        }
        throw new Error('请选择未来的提醒恢复时间')
      }
      reminder.resumeAt = time.toISOString()
    }
    return { due_at, priority: draft.priority, reminder }
  }
  if (!draft.date || !draft.allDay && (!draft.start || !draft.end || draft.end < draft.start)) throw new Error('请填写日期和有效的开始、结束时间')
  let recurrence = originalRecurrence ?? null
  if (series.value && !draft.scope) throw new Error('请选择重复日程的操作范围')
  if (props.entry.id === 'draft' || series.value && draft.scope !== 'THIS') {
    recurrence = draft.recurrence === 'NONE' ? null : { type: draft.recurrence }
    if (draft.recurrence === 'WEEKLY') {
      if (!draft.weekdays.length && series.value) throw new Error('请至少选择一个星期')
      if (draft.weekdays.length) recurrence.weekdays = [...draft.weekdays].sort()
    }
    if (draft.recurrence === 'MONTHLY') {
      if (!Number.isInteger(draft.monthDay) || draft.monthDay < 1 || draft.monthDay > 31) throw new Error('请选择每月 1 至 31 日')
      recurrence.dayOfMonth = draft.monthDay
    }
  }
  let reminder = { type: 'NONE' }
  if (draft.allDay && draft.eventReminder === 'ALL_DAY_AT_TIME') {
    if (!draft.reminderTime) throw new Error('请填写全天提醒时间')
    reminder = { type: 'ALL_DAY_AT_TIME', daysBefore: draft.reminderDay, reminderTime: draft.reminderTime }
  } else if (!draft.allDay && draft.eventReminder === 'BEFORE_DAYS') {
    reminder = { type: 'BEFORE_DAYS', value: 1 }
  } else if (!draft.allDay && /^\d+$/.test(draft.eventReminder)) {
    reminder = { type: 'BEFORE_MINUTES', value: Number(draft.eventReminder) }
  }
  return {
    start_at: clock(draft.date, draft.allDay ? '00:00' : draft.start),
    end_at: clock(draft.date, draft.allDay ? '00:00' : draft.end),
    is_all_day: draft.allDay, recurrence, reminder,
  }
}

async function run(action) {
  if (busy.value || props.loading) return
  const entry = props.entry
  busy.value = true
  error.value = ''
  try {
    await action(entry)
  } catch (failure) {
    if (props.entry !== entry) return
    stale.value = failure.code === 'REVISION_CONFLICT'
    error.value = failure.message
  } finally {
    if (props.entry === entry) busy.value = false
  }
}

function submit(continueAnyway = false) {
  return run(async entry => {
    if (stale.value) throw new Error('请先重新读取当前版本')
    const detail = entry.type === 'note' ? undefined : fields()
    const payload = { detail, title: draft.title, description: descRef.value?.innerHTML ?? '', priority: draft.priority, scope: draft.scope || undefined, revision: revision.value }
    if (entry.type === 'event') {
      const signature = JSON.stringify(detail)
      if (!continueAnyway || checked.value !== signature) {
        try {
          const { conflicts } = await checkEventConflicts(entry.id, detail)
          conflict.value = conflicts.length ? '当前日期与以下日程重叠：' + conflicts.map(item => item.title).join('、') : ''
        } catch (failure) {
          if (failure.status && failure.status < 500) throw failure
          conflict.value = '暂时无法检查当前日期的冲突。'
        }
        checked.value = signature
        if (conflict.value) return
      }
      if (entry.id === 'draft' && detail.recurrence) {
        const intent = JSON.stringify(payload)
        if (!creation || creation.intent !== intent) creation = { intent, key: crypto.randomUUID() }
        payload.key = creation.key
      }
    }
    await props.saveEntry(payload)
  })
}

function remove() {
  return run(async entry => {
    if (stale.value) throw new Error('请先重新读取当前版本')
    if (series.value && !draft.scope) throw new Error('请选择重复日程的删除范围')
    if (!window.confirm('确定按所选范围移入回收箱？')) return
    await props.deleteEntry(entry.id, draft.scope || undefined, revision.value)
  })
}

function setState(action) {
  return run(async entry => {
    if (stale.value) throw new Error('请先重新读取当前版本')
    const { entry: saved } = await changeTodoState(entry.id, action, revision.value)
    revision.value = saved.revision
    status.value = saved.detail.display_status
    emit('state-changed')
  })
}

function reload() {
  return run(async entry => {
    const latest = await readEntry(entry.id)
    if (props.entry !== entry) return
    revision.value = latest.revision
    status.value = latest.detail.display_status
    originalRecurrence = latest.detail.recurrence
    stale.value = false
    error.value = '已读取最新版本，当前输入已保留，请核对后再保存。'
  })
}
</script>

<template>
  <div v-if="entry" class="drawer-root">
    <div class="drawer-root__mask" @click="$emit('close')"></div>

    <aside class="drawer" role="dialog" aria-modal="true" aria-label="编辑条目">
      <header class="drawer__head">
        <div class="drawer__heading">
          <h2 class="drawer__title">{{ headTitle }}</h2>
          <span class="drawer__subtitle">{{ savedLabel }}</span>
        </div>
        <div class="drawer__actions">
          <button type="button" aria-label="更多操作">
            <AppIcon name="ellipsis" :size="17" />
          </button>
          <button type="button" aria-label="关闭" @click="$emit('close')">
            <AppIcon name="x" :size="17" />
          </button>
        </div>
      </header>

      <div class="drawer__body" :class="{ 'drawer__body--loading': loading }">
        <input v-model="draft.title" class="drawer__name" type="text" aria-label="标题" placeholder="请输入标题" />

        <div class="drawer__chips">
          <span class="drawer__type" :class="`drawer__type--${entry.type}`">
            <AppIcon :name="typeIcon" :size="12" />
            {{ entryTypeLabel(entry.type) }}
          </span>
          <span class="drawer__spacer" aria-hidden="true"></span>
          <template v-if="isTodo && entry.id !== 'draft'">
            <span class="rule__label">{{ statusLabel }}</span>
            <button v-if="['OPEN', 'OVERDUE'].includes(status)" class="done-toggle" type="button" :disabled="busy" @click="setState('COMPLETE')">完成</button>
            <button v-if="['OPEN', 'OVERDUE'].includes(status)" class="done-toggle" type="button" :disabled="busy" @click="setState('CANCEL')">取消待办</button>
            <button v-else class="done-toggle" type="button" :disabled="busy" @click="setState('REOPEN')">重开</button>
          </template>
        </div>

        <section class="rich">
          <div class="rich__toolbar" role="toolbar" aria-label="文本格式">
            <button v-for="[name, label] in [['bold', '加粗'], ['italic', '斜体'], ['underline', '下划线']]" :key="name"
              class="rich__tool" type="button" :aria-label="label" @mousedown.prevent @click="applyFormat(name)">
              <AppIcon :name="name" :size="14" />
            </button>
          </div>
          <div
            ref="descRef"
            class="rich__input rich__contenteditable"
            contenteditable="true"
            role="textbox"
            aria-label="描述"
            aria-multiline="true"
          ></div>
        </section>

        <section v-if="entry.type !== 'note'" class="rules">
          <button class="rules__head" type="button" @click="timeOpen = !timeOpen">
            <span>时间规则</span>
            <AppIcon :name="timeOpen ? 'chevron-up' : 'chevron-down'" :size="13" />
          </button>
          <div v-if="timeOpen" class="rules__list">
            <label v-if="isTodo" class="rule">截止形式
              <SelectField v-model="draft.deadline" :options="deadlineOptions" />
            </label>
            <label v-else class="rule rule--check"><input v-model="draft.allDay" type="checkbox" @change="draft.eventReminder = 'NONE'" /> 全天日程</label>
            <label v-if="!isTodo || draft.deadline !== 'NONE'" class="rule">日期
              <DateField v-model="draft.date" />
            </label>
            <label v-if="isTodo ? draft.deadline === 'DATETIME' : !draft.allDay" class="rule">
              {{ isTodo ? '截止时间' : '开始时间' }}
              <TimeField v-model="draft.start" />
            </label>
            <label v-if="!isTodo && !draft.allDay" class="rule">结束时间
              <TimeField v-model="draft.end" />
            </label>
            <template v-if="isTodo">
              <label class="rule">截止提醒
                <SelectField v-model="draft.todoReminder" :options="todoReminderOptions" />
              </label>
              <label v-if="draft.todoReminder === 'PAUSED'" class="rule">恢复时间（北京时间）
                <span class="rule__pair">
                  <DateField v-model="resumeDate" />
                  <TimeField v-model="resumeTime" />
                </span>
              </label>
              <p v-if="entry.detail?.reminder?.mode === 'PAUSED' && entry.detail?.effectiveReminderMode === 'ENABLED'">暂停已结束，提醒已恢复。</p>
            </template>
            <template v-else>
              <label v-if="series" class="rule">操作范围
                <SelectField v-model="draft.scope" :options="scopeFieldOptions" />
              </label>
              <p v-if="series && draft.scope === 'ENTIRE_SERIES'">修改保留已发生的日程，移入回收箱会包含整个系列。</p>
              <label v-if="entry.id === 'draft' || series" class="rule">重复
                <SelectField
                  v-model="draft.recurrence"
                  :options="recurrenceOptions"
                  :disabled="series && (!draft.scope || draft.scope === 'THIS')"
                  @change="setRecurrenceDefaults"
                />
              </label>
              <fieldset v-if="draft.recurrence === 'WEEKLY'" :disabled="series && (!draft.scope || draft.scope === 'THIS')">
                <legend>每周重复的星期</legend>
                <label v-for="(day, index) in weekdays" :key="day">
                  <input v-model="draft.weekdays" type="checkbox" :value="index + 1" /> <span>周{{ day }}</span>
                </label>
              </fieldset>
              <label v-if="draft.recurrence === 'MONTHLY'" class="rule">每月重复日期
                <input v-model.number="draft.monthDay" class="rule__input" type="number" min="1" max="31" :disabled="series && (!draft.scope || draft.scope === 'THIS')" />
              </label>
              <label class="rule">日程提醒
                <SelectField v-model="draft.eventReminder" :options="eventReminderOptions" />
              </label>
              <div v-if="draft.allDay && draft.eventReminder === 'ALL_DAY_AT_TIME'" class="rule">
                <SelectField v-model="draft.reminderDay" :options="reminderDayOptions" />
                <TimeField v-model="draft.reminderTime" />
              </div>
            </template>
          </div>
        </section>

        <section v-if="entry.type === 'todo'" class="priority">
          <span class="priority__label">优先级</span>
          <div class="priority__row" role="group" aria-label="优先级选择">
            <button
              v-for="option in priorities"
              :key="option.value"
              class="priority__chip"
              :class="{ 'priority__chip--active': draft.priority === option.value }"
              type="button"
              :aria-pressed="draft.priority === option.value"
              @click="draft.priority = option.value"
            >
              {{ option.label }}
            </button>
          </div>
        </section>

        <section class="related">
          <div class="tags__head">
            <span>关联条目</span>
            <div class="tags__head-actions">
              <button
                v-if="entry.type !== 'todo'"
                class="tags__add"
                type="button"
                aria-label="添加待办"
                title="添加待办"
                @click="$emit('pick-related')"
              >
                <AppIcon name="square-check" :size="12" />
              </button>
              <button
                v-if="entry.type !== 'note'"
                class="tags__add"
                type="button"
                aria-label="添加备忘"
                title="添加备忘"
                @click="$emit('pick-note')"
              >
                <AppIcon name="file-text" :size="12" />
              </button>
            </div>
          </div>
          <div v-if="relatedItems.length" class="related__list">
            <div v-for="item in relatedItems" :key="`${item.refType}-${item.id}`" class="related__row">
              <span
                class="related__icon"
                :class="item.refType === 'todo' ? 'related__icon--todo' : 'related__icon--note'"
              >
                <AppIcon :name="item.refType === 'todo' ? 'square-check' : 'file-text'" :size="11" />
              </span>
              <button type="button" class="related__title" @click="$emit('open-related', item.id)">{{ item.title }}</button>
              <button
                type="button"
                class="related__remove"
                @click="$emit('remove-related', { type: item.refType, id: item.id })"
              >
                <AppIcon name="x" :size="9" />
              </button>
            </div>
          </div>
          <span v-else class="tags__empty">还没有关联条目，点右侧按钮添加</span>
        </section>
      </div>

      <div v-if="error || conflict" class="drawer__message" role="status">
        {{ error || conflict }}
        <button v-if="stale" class="drawer__message-action" type="button" :disabled="busy" @click="reload">重新读取</button>
        <button v-else-if="conflict" class="drawer__message-action drawer__message-action--primary" type="button" :disabled="busy" @click="submit(true)">仍然保存</button>
      </div>
      <footer class="drawer__foot">
        <button class="drawer__delete" type="button" v-if="entry.id !== 'draft'" aria-label="移入回收箱" title="移入回收箱" :disabled="busy" @click="remove">
          <AppIcon name="trash" :size="16" />
        </button>
        <span class="drawer__spacer" aria-hidden="true"></span>
        <button class="drawer__cancel" type="button" @click="$emit('close')">取消</button>
        <button class="drawer__save" type="button" :disabled="busy || loading" @click="submit()">保存更改</button>
      </footer>
    </aside>
  </div>
</template>

<style scoped>
.drawer__message {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-8);
  margin: 0 var(--space-20) var(--space-12);
  padding: var(--space-10) var(--space-12);
  border: 1px solid var(--color-border);
  border-left: 3px solid var(--color-brand);
  border-radius: var(--radius-8);
  background: var(--color-bg-input);
  font-size: var(--font-size-11);
  line-height: var(--line-height-base);
  color: var(--color-text-secondary);
  overflow-wrap: anywhere;
}

.drawer__message-action {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 24px;
  padding: 0 var(--space-12);
  border: 1px solid transparent;
  border-radius: var(--radius-full);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-10);
  font-weight: var(--font-weight-medium);
  color: var(--color-ai-button-text);
  cursor: pointer;
  transition: background 0.15s, color 0.15s, border-color 0.15s;
}

.drawer__message-action:hover:not(:disabled) {
  border-color: var(--color-border-selected);
  background: var(--color-bg-active);
  color: var(--color-text-strong);
}

.drawer__message-action:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.drawer__message-action--primary {
  background: var(--color-brand);
  color: var(--color-text-inverse);
}

.drawer__message-action--primary:hover:not(:disabled) {
  border-color: transparent;
  background: var(--color-brand-hover);
  color: var(--color-text-inverse);
}

.drawer-root {
  position: fixed;
  inset: 0;
  z-index: 40;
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
  width: var(--drawer-width);
  height: 100%;
  background: var(--color-bg-card);
  box-shadow: var(--shadow-drawer);
}

.drawer__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  flex-shrink: 0;
  padding: var(--space-20) var(--space-20) var(--space-12);
}

.drawer__heading {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
}

.drawer__title {
  font-size: var(--font-size-13);
  font-weight: var(--font-weight-bold);
  color: var(--color-text-primary);
}

.drawer__subtitle {
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.drawer__actions {
  display: flex;
  gap: var(--space-4);
  color: var(--color-text-secondary);
}

.drawer__actions button {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--radius-6);
}

.drawer__actions button:hover {
  background: var(--color-bg-page);
}

.drawer__body {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: var(--space-16);
  padding: 0 var(--space-20) var(--space-24);
  overflow-y: auto;
}

.drawer__body--loading {
  opacity: 0.6;
}

.drawer__name {
  width: 100%;
  padding: var(--space-2) 0;
  font-size: var(--font-size-22);
  font-weight: var(--font-weight-bold);
  line-height: 1.4;
  color: var(--color-text-primary);
}

.drawer__chips {
  display: flex;
  align-items: center;
  gap: var(--space-8);
}

.drawer__type {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  height: 22px;
  padding: 0 var(--space-8);
  border-radius: var(--radius-5);
  font-size: var(--font-size-10);
}

.drawer__type--event {
  background: var(--color-tag-blue-bg);
  color: var(--color-tag-blue-text);
}

.drawer__type--todo {
  background: var(--color-tag-amber-bg);
  color: var(--color-tag-amber-text);
}

.drawer__type--note {
  background: var(--color-tag-purple-bg);
  color: var(--color-tag-purple-text);
}

.drawer__spacer {
  flex: 1;
}

.done-toggle {
  display: inline-flex;
  align-items: center;
  gap: var(--space-5);
  height: 22px;
  padding: 0 var(--space-10);
  border-radius: var(--radius-full);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-10);
  color: var(--color-ai-button-text);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.done-toggle:hover:not(:disabled) {
  background: var(--color-brand);
  color: var(--color-text-inverse);
}

.done-toggle:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.done-toggle__box {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 14px;
  height: 14px;
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-3);
  color: var(--color-text-inverse);
}

.done-toggle__box--on {
  border-color: var(--color-brand);
  background: var(--color-brand);
}

.rich {
  overflow: hidden;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-8);
}

.rich__toolbar {
  display: flex;
  align-items: center;
  gap: var(--space-2);
  height: 36px;
  padding: 0 var(--space-8);
  border-bottom: 1px solid var(--color-border);
}

.rich__tool {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  border-radius: var(--radius-6);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.rich__tool:hover {
  background: var(--color-bg-active);
  color: var(--color-text-primary);
}

.rich__input {
  display: block;
  width: 100%;
  min-height: 148px;
  padding: var(--space-10) var(--space-12);
  font-size: var(--font-size-12);
  line-height: 1.8;
  color: var(--color-text-primary);
  resize: vertical;
}

.rich__contenteditable {
  outline: none;
  overflow-y: auto;
  word-wrap: break-word;
  white-space: pre-wrap;
}

.rich__contenteditable:empty::before {
  content: '补充说明、议程或备注…';
  color: var(--color-text-muted);
  pointer-events: none;
}

.rich__contenteditable b,
.rich__contenteditable strong {
  font-weight: var(--font-weight-bold);
}

.rich__contenteditable i,
.rich__contenteditable em {
  font-style: italic;
}

.rich__contenteditable u {
  text-decoration: underline;
}

.rules {
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
}

.rules__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-6);
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-secondary);
  cursor: pointer;
}

.rules__head:hover {
  color: var(--color-text-primary);
}

.rules__list p, .rules__list fieldset { font-size: var(--font-size-11); color: var(--color-text-secondary); }
.rules__list fieldset {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-6);
  padding: var(--space-10);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-10);
}

.rules__list fieldset legend {
  padding: 0 var(--space-4);
  margin-bottom: var(--space-2);
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.rules__list fieldset label {
  position: relative;
  display: inline-flex;
  align-items: center;
  height: 26px;
  padding: 0 var(--space-10);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-full);
  background: var(--color-bg-input);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}

.rules__list fieldset label:hover {
  border-color: var(--color-border-selected);
  background: var(--color-bg-card);
}

.rules__list fieldset label:has(input:checked) {
  border-color: var(--color-brand);
  background: var(--color-brand);
  color: var(--color-text-inverse);
}

.rules__list fieldset label:has(input:focus-visible) {
  border-color: var(--color-brand);
}

.rules__list fieldset input {
  position: absolute;
  width: 1px;
  height: 1px;
  opacity: 0;
  pointer-events: none;
}

.rules__list fieldset:disabled label {
  cursor: not-allowed;
  opacity: 0.55;
}

.rules__list {
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
}

.rule {
  flex-wrap: wrap;
  color: var(--color-text-secondary);
  font-size: var(--font-size-11);
  display: flex;
  align-items: center;
  gap: var(--space-8);
}

.rule__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  flex-shrink: 0;
  border-radius: var(--radius-6);
  background: var(--color-bg-page);
  color: var(--color-text-secondary);
}

.rule--check {
  cursor: pointer;
}

.rule--check input {
  width: 14px;
  height: 14px;
  accent-color: var(--color-brand);
  cursor: pointer;
}

.rule__label {
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.rule__input {
  height: 30px;
  margin-left: auto;
  padding: 0 var(--space-8) 0 var(--space-10);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-7);
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  background: var(--color-bg-input);
  transition: border-color 0.15s, background 0.15s;
}

.rule__input:hover {
  border-color: var(--color-border-selected);
  background: var(--color-bg-card);
}

.rule__input:focus {
  outline: none;
  border-color: var(--color-brand);
  background: var(--color-bg-card);
}

.rule__pair {
  display: flex;
  align-items: center;
  gap: var(--space-6);
  margin-left: auto;
}

.rule__time-sep {
  font-size: var(--font-size-11);
  color: var(--color-text-muted);
}

.linked {
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
}

.tags__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-secondary);
}

.tags__add {
  display: flex;
  color: var(--color-text-muted);
}

.tags__add:hover {
  color: var(--color-text-secondary);
}

.tags__empty {
  font-size: var(--font-size-11);
  color: var(--color-text-muted);
}

.tags__head-actions {
  display: flex;
  gap: var(--space-4);
}

.priority {
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
}

.priority__label {
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-secondary);
}

.priority__row {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-6);
}

.priority__chip {
  height: 26px;
  padding: 0 var(--space-12);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-full);
  background: var(--color-bg-input);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}

.priority__chip:hover {
  border-color: var(--color-border-selected);
  background: var(--color-bg-card);
  color: var(--color-text-primary);
}

.priority__chip--active {
  border-color: var(--color-brand);
  background: var(--color-brand);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}

.related {
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
}

.related__list {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.related__row {
  display: flex;
  align-items: center;
  gap: var(--space-8);
  padding: var(--space-8);
  border-radius: var(--radius-8);
  background: var(--color-bg-page);
}

.related__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  flex-shrink: 0;
  border-radius: var(--radius-5);
}

.related__icon--todo {
  background: var(--color-tag-amber-bg);
  color: var(--color-tag-amber-text);
}

.related__icon--note {
  background: var(--color-tag-purple-bg);
  color: var(--color-tag-purple-text);
}

.related__title {
  flex: 1;
  overflow: hidden;
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.related__remove {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  flex-shrink: 0;
  border-radius: var(--radius-4);
  color: var(--color-text-muted);
  opacity: 0.6;
}

.related__remove:hover {
  background: var(--color-border);
  color: #b45454;
  opacity: 1;
}

.linked__row {
  display: flex;
  align-items: center;
  gap: var(--space-8);
  padding: var(--space-8);
  border-radius: var(--radius-8);
  background: var(--color-tag-amber-bg);
}

.linked__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  flex-shrink: 0;
  border-radius: var(--radius-5);
  background: rgba(255, 255, 255, 0.7);
  color: var(--color-tag-amber-text);
}

.linked__title {
  flex: 1;
  overflow: hidden;
  font-size: var(--font-size-11);
  color: var(--color-tag-amber-text);
  text-align: left;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.linked__arrow {
  color: var(--color-tag-amber-text);
}

.drawer__foot {
  display: flex;
  align-items: center;
  gap: var(--space-8);
  flex-shrink: 0;
  height: 64px;
  padding: 0 var(--space-20);
  border-top: 1px solid var(--color-border);
}

.drawer__delete {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  flex-shrink: 0;
  border-radius: var(--radius-7);
  color: var(--color-text-secondary);
}

.drawer__delete:hover {
  background: var(--color-bg-page);
  color: #b45454;
}

.drawer__cancel {
  width: 72px;
  height: 32px;
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-7);
  font-size: var(--font-size-12);
  color: var(--color-text-secondary);
}

.drawer__save {
  height: 32px;
  padding: 0 var(--space-16);
  border-radius: var(--radius-7);
  background: var(--color-brand);
  font-size: var(--font-size-12);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}

.drawer__save:hover {
  background: #4c6d90;
}
</style>
