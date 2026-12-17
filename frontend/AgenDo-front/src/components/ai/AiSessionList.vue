<script setup>
import { computed, nextTick, ref } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import { useAiStore } from '@/stores/ai'

defineProps({ collapsed: { type: Boolean, default: false } })
defineEmits(['toggle'])

const ai = useAiStore()
const editingId = ref(null)
const editTitle = ref('')
const inputRef = ref(null)

const DAY = 86400000
const startOfToday = () => {
  const d = new Date()
  d.setHours(0, 0, 0, 0)
  return d.getTime()
}

const pad = (n) => String(n).padStart(2, '0')
const itemTime = (t) => {
  const d = new Date(t)
  if (t >= startOfToday()) return `${pad(d.getHours())}:${pad(d.getMinutes())}`
  return `${d.getMonth() + 1}月${d.getDate()}日`
}

/** 按时间分组：今天 / 近七天 / 近三个月 / 更早 */
const groups = computed(() => {
  const today = startOfToday()
  const weekAgo = today - 6 * DAY
  const threeMonthsAgo = today - 90 * DAY
  const buckets = [
    { key: 'today', label: '今天', items: [] },
    { key: 'week', label: '近七天', items: [] },
    { key: 'month', label: '近三个月', items: [] },
    { key: 'earlier', label: '更早', items: [] },
  ]
  for (const s of ai.sessions) {
    if (s.updatedAt >= today) buckets[0].items.push(s)
    else if (s.updatedAt >= weekAgo) buckets[1].items.push(s)
    else if (s.updatedAt >= threeMonthsAgo) buckets[2].items.push(s)
    else buckets[3].items.push(s)
  }
  return buckets.filter((g) => g.items.length)
})

const beginEdit = (s) => {
  editingId.value = s.id
  editTitle.value = s.title
  nextTick(() => inputRef.value?.focus())
}
const commitEdit = () => {
  const id = editingId.value
  if (!id) return
  const text = editTitle.value.trim()
  if (text) ai.renameSession(id, text)
  editingId.value = null
}
const cancelEdit = () => { editingId.value = null }
const remove = (s) => {
  if (window.confirm(`删除对话「${s.title}」？此操作不可撤销。`)) ai.deleteSession(s.id)
}
</script>

<template>
  <aside class="ai-sessions" :class="{ 'ai-sessions--collapsed': collapsed }" aria-label="历史对话">
    <div class="ai-sessions__head">
      <button class="ai-sessions__new" type="button" aria-label="新建对话" @click="ai.newSession()">
        <AppIcon name="plus" :size="14" />
        <span v-if="!collapsed">新建对话</span>
      </button>
      <button
        class="ai-sessions__toggle"
        type="button"
        :aria-label="collapsed ? '展开对话列表' : '收起对话列表'"
        @click="$emit('toggle')"
      >
        <AppIcon :name="collapsed ? 'panel-left-open' : 'panel-left-close'" :size="15" />
      </button>
    </div>

    <div v-if="!collapsed" class="ai-sessions__body">
      <div v-if="!groups.length" class="ai-sessions__empty">暂无对话</div>

      <div v-for="group in groups" :key="group.key" class="ai-sessions__group">
        <div class="ai-sessions__group-label">{{ group.label }}</div>

        <button
          v-for="s in group.items"
          :key="s.id"
          type="button"
          class="ai-sessions__item"
          :class="{ 'ai-sessions__item--active': s.id === ai.activeSessionId }"
          @click="ai.switchSession(s.id)"
        >
          <AppIcon name="message-circle" :size="13" class="ai-sessions__item-icon" />

          <template v-if="editingId === s.id">
            <input
              ref="inputRef"
              v-model="editTitle"
              class="ai-sessions__item-input"
              maxlength="40"
              @click.stop
              @keyup.enter="commitEdit"
              @keyup.esc="cancelEdit"
              @blur="commitEdit"
            />
          </template>
          <template v-else>
            <span class="ai-sessions__item-title" :title="s.title" @dblclick.stop="beginEdit(s)">{{ s.title }}</span>
            <span class="ai-sessions__item-time">{{ itemTime(s.updatedAt) }}</span>
            <span class="ai-sessions__item-actions">
              <button type="button" class="ai-sessions__item-btn" aria-label="重命名" @click.stop="beginEdit(s)">
                <AppIcon name="pencil" :size="12" />
              </button>
              <button type="button" class="ai-sessions__item-btn" aria-label="删除" @click.stop="remove(s)">
                <AppIcon name="trash" :size="12" />
              </button>
            </span>
          </template>
        </button>
      </div>
    </div>
  </aside>
</template>

<style scoped>
.ai-sessions {
  display: flex;
  flex-direction: column;
  width: 208px;
  flex-shrink: 0;
  border-right: 1px solid var(--color-border);
  background: var(--color-bg-page);
}

.ai-sessions--collapsed {
  width: 56px;
}

.ai-sessions__head {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  padding: 12px 10px;
}

.ai-sessions__new {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  flex: 1;
  height: 32px;
  padding: 0 10px;
  border-radius: var(--radius-8);
  background: var(--color-brand);
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
  transition: background 0.15s ease;
}

.ai-sessions__new:hover {
  background: var(--color-brand-hover);
}

.ai-sessions--collapsed .ai-sessions__new {
  flex: none;
  width: 32px;
  padding: 0;
}

.ai-sessions__toggle {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  flex-shrink: 0;
  border-radius: var(--radius-6);
  color: var(--color-text-muted);
  transition: background 0.15s ease, color 0.15s ease;
}

.ai-sessions__toggle:hover {
  background: var(--color-bg-active);
  color: var(--color-text-secondary);
}

.ai-sessions__body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 2px 8px 12px;
  scrollbar-width: thin;
  scrollbar-color: transparent transparent;
}

.ai-sessions__body:hover {
  scrollbar-color: var(--color-border) transparent;
}

.ai-sessions__body::-webkit-scrollbar {
  width: 6px;
}

.ai-sessions__body::-webkit-scrollbar-thumb {
  border-radius: var(--radius-full);
  background: transparent;
}

.ai-sessions__body:hover::-webkit-scrollbar-thumb {
  background: var(--color-border);
}

.ai-sessions__empty {
  padding: 24px 8px;
  text-align: center;
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.ai-sessions__group-label {
  padding: 10px 8px 6px;
  font-size: var(--font-size-9);
  font-weight: var(--font-weight-bold);
  color: var(--color-text-muted);
  letter-spacing: 0.02em;
}

.ai-sessions__item {
  position: relative;
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  padding: 8px;
  border-radius: var(--radius-8);
  text-align: left;
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  transition: background 0.15s ease, color 0.15s ease;
}

.ai-sessions__item:hover {
  background: var(--color-bg-active);
}

.ai-sessions__item--active {
  background: var(--color-bg-active);
  color: var(--color-text-primary);
}

.ai-sessions__item-icon {
  flex-shrink: 0;
  color: var(--color-text-muted);
}

.ai-sessions__item--active .ai-sessions__item-icon {
  color: var(--color-brand);
}

.ai-sessions__item-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ai-sessions__item-time {
  flex-shrink: 0;
  font-size: var(--font-size-9);
  color: var(--color-text-muted);
}

.ai-sessions__item-actions {
  display: flex;
  gap: 2px;
  flex-shrink: 0;
  opacity: 0;
  transition: opacity 0.15s ease;
}

.ai-sessions__item:hover .ai-sessions__item-actions,
.ai-sessions__item--active .ai-sessions__item-actions {
  opacity: 1;
}

.ai-sessions__item-btn {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: var(--radius-5);
  color: var(--color-text-muted);
  transition: background 0.15s ease, color 0.15s ease;
}

.ai-sessions__item-btn:hover {
  background: var(--color-bg-card);
  color: var(--color-text-primary);
}

.ai-sessions__item-input {
  flex: 1;
  min-width: 0;
  height: 24px;
  padding: 0 6px;
  border: 1px solid var(--color-brand);
  border-radius: var(--radius-5);
  background: var(--color-bg-card);
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  outline: none;
}
</style>
