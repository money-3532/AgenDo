<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useCalendarStore, clampSidebarWidth, SIDEBAR_MIN_WIDTH } from '@/stores/calendar'
import { useWorkspaceStore } from '@/stores/workspace'
import { useAiStore } from '@/stores/ai'
import { createEntry, setEntryRelatedRefs, importToCalendar, removeFromCalendar, importToTodos, removeFromTodos } from '@/api'
import { formatDateCN } from '@/utils/date'
import AppSidebar from './AppSidebar.vue'
import WorkspaceTopBar from './WorkspaceTopBar.vue'
import EntryDrawer from '@/components/panel/EntryDrawer.vue'
import AiTaskDrawer from '@/components/panel/AiTaskDrawer.vue'
import EntryHoverPreview from '@/components/panel/EntryHoverPreview.vue'
import ListPickerModal from '@/components/notes/ListPickerModal.vue'
import TodoPickerModal from '@/components/notes/TodoPickerModal.vue'
import NotePickerModal from '@/components/notes/NotePickerModal.vue'
import ImportDateModal from '@/components/ImportDateModal.vue'
import AiPendingCard from '@/components/ai/AiPendingCard.vue'

const route = useRoute()
const router = useRouter()
const cal = useCalendarStore()
const ws = useWorkspaceStore()
const ai = useAiStore()
const todoPickerVisible = ref(false)
const notePickerVisible = ref(false)
const importModalVisible = ref(false)
const importModalEntry = ref(null)

/** 侧栏：宽度在 [200, min(400, 视口-900)] 之间拖拽调整，收起后变成 64px 图标栏 */
const SIDEBAR_WIDTH_KEY = 'agendo-sidebar-width'
const SIDEBAR_RAIL_WIDTH = 64
const sidebarCollapsed = ref(false)
const dragState = { active: false, startX: 0, startWidth: 0 }
const sidebarStyle = computed(() => ({
  width: sidebarCollapsed.value ? `${SIDEBAR_RAIL_WIDTH}px` : `${cal.sidebarWidth}px`,
  transition: cal.sidebarDragging ? 'none' : 'width 0.18s ease',
}))

const toggleSidebar = () => {
  sidebarCollapsed.value = !sidebarCollapsed.value
}

const persistSidebarWidth = () => {
  try {
    localStorage.setItem(SIDEBAR_WIDTH_KEY, String(Math.round(cal.sidebarWidth)))
  } catch {
    /* 隐私模式下写入失败时忽略 */
  }
}

const onHandlePointerDown = (event) => {
  if (event.button !== 0) return
  dragState.active = true
  dragState.startX = event.clientX
  // 图标栏状态下起始宽度按 64 计算，向右拖出一段距离后跳回展开态
  dragState.startWidth = sidebarCollapsed.value ? SIDEBAR_RAIL_WIDTH : cal.sidebarWidth
  cal.sidebarDragging = true
  event.currentTarget.setPointerCapture?.(event.pointerId)
}

const onHandlePointerMove = (event) => {
  if (!dragState.active) return
  const delta = event.clientX - dragState.startX

  // 从图标栏向右拖：跳出侧栏，再接续调整宽度
  if (sidebarCollapsed.value) {
    if (delta < 4) return
    sidebarCollapsed.value = false
    dragState.startX = event.clientX
    dragState.startWidth = cal.sidebarWidth
    return
  }

  cal.sidebarWidth = clampSidebarWidth(dragState.startWidth + delta)
}

const onHandlePointerUp = (event) => {
  if (!dragState.active) return
  dragState.active = false
  cal.sidebarDragging = false
  event.currentTarget.releasePointerCapture?.(event.pointerId)

  // 拖到最小宽度即收起为图标栏
  if (!sidebarCollapsed.value && cal.sidebarWidth <= SIDEBAR_MIN_WIDTH) {
    sidebarCollapsed.value = true
  }
  persistSidebarWidth()
}

const navKey = computed(() => {
  if (route.name === 'todos') return 'todos'
  if (route.name === 'notes' || route.name === 'note-detail') return 'notes'
  return 'calendar'
})

/** 侧栏「新建」按钮文案随当前页面变化 */
const newEntryLabel = computed(() => {
  if (navKey.value === 'todos') return '新建待办'
  if (navKey.value === 'notes') return '新建笔记'
  return '新建日程'
})

/** 日程页标题下方轮播的句子 */
const CALENDAR_HINTS = [
  '把重要的事，放在合适的时间。',
  '时间有限，只留给值得的事。',
  '有序安排，是给自己的温柔。',
  '先分清轻重，再奔赴日常。',
  '掌控节奏，而非被时间推着走。',
  '每一天，都有它该完成的事。',
  '不必填满日程，只安排真心想做的。',
  '好好规划，是为了从容生活。',
  '要事不拖延，琐事不纠缠。',
  '合理分配时光，慢慢靠近目标。',
  '最好的效率，是懂得取舍。',
  '规划不是束缚，是留出余地。',
  '把精力，留给真正重要的选择。',
]

const page = computed(() => {
  if (navKey.value === 'todos') {
    return {
      title: '待办中心',
      hint: '把今天要完成的事，一件件划掉。',
      search: '搜索待办与笔记',
    }
  }
  if (navKey.value === 'notes') {
    return {
      title: '备忘笔记',
      hint: '',
      search: '搜索笔记与标签',
    }
  }
  return {
    title: '我的日程',
    hint: CALENDAR_HINTS[0],
    hints: CALENDAR_HINTS,
    search: '搜索日程、待办与备忘',
  }
})

/** 侧栏上下文列表：仅备忘录页展示笔记目录，其余页面隐藏 */
const sidebarContext = computed(() => {
  if (navKey.value === 'notes') {
    return {
      kind: 'notes',
      items: ws.notes,
      activeId: route.params.id,
    }
  }
  return null
})

const navCounts = computed(() => {
  const { calendar, todos, notes } = ws.counts
  return calendar || todos || notes ? ws.counts : cal.navCounts
})

const hoverPreviewData = computed(() => {
  const { entry } = cal.hoverPreview
  if (!entry) return cal.hoverPreview

  const relatedRefs = entry.related_refs || []
  const related = relatedRefs
    .map((ref) => {
      // 优先从工作区数据解析，回落到日历条目（保证跨日期关联也能显示）
      const fallback = cal.entries.find((e) => e.id === ref.id) || null
      if (ref.type === 'todo') {
        const todo = ws.todos.find((t) => t.id === ref.id) || fallback
        if (!todo) return null
        return { entry: todo, detail: ws.todoDetails[todo.id] || cal.details[todo.id] || null }
      }
      const note = ws.notes.find((n) => n.id === ref.id) || fallback
      if (!note) return null
      return { entry: note, detail: null }
    })
    .filter(Boolean)

  return { ...cal.hoverPreview, detail: cal.details[entry.id], related }
})

const handleSignOut = async () => {
  await ws.logout()
  router.push('/login')
}

const handleSettings = () => {
  ws.showToast('设置功能即将上线')
}

const handleNav = (key) => {
  if (key === 'ai') {
    ai.openTask()
    return
  }
  if (key === 'calendar') router.push('/')
  if (key === 'todos') router.push('/todos')
  if (key === 'notes') router.push('/notes')
}

const handleCreateContext = async (kind) => {
  if (kind === 'notes') {
    const note = await createEntry({ type: 'note', title: '未命名笔记', description: '' })
    await ws.loadNotes()
    router.push(`/notes/${note.id}`)
    ws.showToast('已新建笔记')
    return
  }
  cal.openDraft({ type: 'todo' })
}

const handleNewEntry = () => {
  if (navKey.value === 'notes') {
    handleCreateContext('notes')
    return
  }
  if (navKey.value === 'todos') {
    cal.openDraft({ type: 'todo' })
    return
  }
  cal.openDraft()
}

const handleSave = async (payload) => {
  if (payload && payload.type === 'open-note') {
    cal.closeEntry()
    router.push(`/notes/${payload.id}`)
    return
  }
  await cal.saveEntry(payload)
  await Promise.all([ws.refreshMeta(), ws.loadTodos()])
}

const handleDelete = async (id) => {
  await cal.removeEntry(id)
  await Promise.all([ws.refreshMeta(), ws.loadTodos()])
}

/** 悬浮窗内勾选待办：同步工作区与日历副本，避免两处状态不一致 */
const handlePreviewToggle = async (id) => {
  await ws.toggleTodo(id)
  const entry = cal.entries.find((item) => item.id === id)
  const todo = ws.todos.find((item) => item.id === id)
  if (entry && todo) entry.completion_status = todo.completion_status
}

const handleSelectList = (listId) => {
  router.push({ path: '/todos', query: { list: listId } })
}

const ensureRelatedRefs = () => {
  if (cal.drawerEntry && !cal.drawerEntry.related_refs) {
    cal.drawerEntry.related_refs = []
  }
}

/** 统一持久化 refs：draft 随保存一起提交，已存在条目立即写 /relations */
const persistRefs = (newRefs) => {
  if (!cal.drawerEntry) return
  cal.drawerEntry.related_refs = newRefs
  // 同步更新 cal.entries 里的对应对象（entriesByDate 是 getter，会自动跟上）
  const mirror = cal.entries.find((e) => e.id === cal.drawerEntry.id)
  if (mirror) mirror.related_refs = newRefs
  if (cal.drawerEntry.id === 'draft') return
  setEntryRelatedRefs(cal.drawerEntry.id, newRefs, cal.drawerEntry.type).catch(() => {
    ws.showToast('关联更新失败，请稍后重试')
  })
}

const handleRelatedConfirm = (ids) => {
  todoPickerVisible.value = false
  ensureRelatedRefs()
  let added = 0
  const current = cal.drawerEntry.related_refs || []
  for (const id of ids || []) {
    if (!current.some((r) => r.type === 'todo' && r.id === id)) {
      current.push({ type: 'todo', id })
      added++
    }
  }
  persistRefs(current)
  ws.showToast(added ? `已关联 ${added} 条待办` : '未选择待办')
}

const handleNotePicked = (note) => {
  notePickerVisible.value = false
  if (!note) return
  ensureRelatedRefs()
  const current = cal.drawerEntry.related_refs || []
  if (!current.some((r) => r.type === 'note' && r.id === note.id)) {
    current.push({ type: 'note', id: note.id })
    persistRefs(current)
    ws.showToast(`已关联备忘「${note.title}」`)
  }
}

const handleRemoveRelated = ({ type, id }) => {
  ensureRelatedRefs()
  const current = (cal.drawerEntry.related_refs || []).filter(
    (r) => !(r.type === type && r.id === id),
  )
  persistRefs(current)
}

/** 笔记 / 待办导入到日程：打开日期选择弹窗 */
const handleImportNote = (entry) => {
  if (!entry) return
  const fresh =
    ws.notes.find((n) => n.id === entry.id) ||
    ws.todos.find((t) => t.id === entry.id) ||
    cal.entries.find((e) => e.id === entry.id) ||
    entry
  importModalEntry.value = fresh
  importModalVisible.value = true
}

/** 导入 / 移除后用最新数据刷新弹窗里的条目，保证「已导入到」列表实时更新 */
const refreshImportEntry = () => {
  if (!importModalEntry.value) return
  const id = importModalEntry.value.id
  const fresh =
    ws.notes.find((n) => n.id === id) ||
    ws.todos.find((t) => t.id === id) ||
    cal.entries.find((e) => e.id === id)
  if (fresh) importModalEntry.value = fresh
}

const handleImportConfirm = async (dateKey) => {
  const entry = importModalEntry.value
  if (!entry || !dateKey) return
  await importToCalendar(entry.id, dateKey)
  await Promise.all([cal.load(), ws.loadNotes(), ws.loadTodos()])
  refreshImportEntry()
  ws.showToast(`已导入到日程：${formatDateCN(dateKey)}`)
}

const handleImportRemove = async (dateKey) => {
  const entry = importModalEntry.value
  if (!entry) return
  await removeFromCalendar(entry.id, dateKey)
  await Promise.all([cal.load(), ws.loadNotes(), ws.loadTodos()])
  refreshImportEntry()
  ws.showToast('已从日程移除')
}

const closeImportModal = () => {
  importModalVisible.value = false
  importModalEntry.value = null
}

/** 笔记导入到待办中心：点击切换（已导入则移除），原笔记仍保留在备忘笔记 */
const handleToggleImportTodos = async (note) => {
  if (!note) return
  if (note.imported_to_todos) {
    await removeFromTodos(note.id)
    ws.showToast('已从待办中心移除')
  } else {
    await importToTodos(note.id)
    ws.showToast(`已导入到待办中心：${note.title}`)
  }
  await ws.loadNotes()
}

onMounted(() => {
  // 恢复的宽度需按当前视口重新约束，避免小屏下挤压工作区
  cal.sidebarWidth = clampSidebarWidth(cal.sidebarWidth)
  ws.bootstrap()
  cal.loadSummary()
  ai.bootstrap()
})
</script>

<template>
  <div class="app-shell">
    <AppSidebar
      :style="sidebarStyle"
      :collapsed="sidebarCollapsed"
      :user="ws.user || cal.summary?.user"
      :briefing="cal.summary?.briefing"
      :counts="navCounts"
      :active-key="navKey"
      :context="sidebarContext"
      :new-label="newEntryLabel"
      @toggle="toggleSidebar"
      @new-entry="handleNewEntry"
      @select="handleNav"
      @open-ai="ai.openTask"
      @select-note="(id) => router.push(`/notes/${id}`)"
      @select-list="handleSelectList"
      @create-context="handleCreateContext"
      @import-note="handleImportNote"
      @import-note-todos="handleToggleImportTodos"
      @sign-out="handleSignOut"
      @settings="handleSettings"
    />

    <div class="workspace">
      <div
        class="splitter"
        :class="{ 'splitter--active': cal.sidebarDragging }"
        role="separator"
        aria-orientation="vertical"
        title="拖动调整侧栏宽度"
        @pointerdown.prevent="onHandlePointerDown"
        @pointermove="onHandlePointerMove"
        @pointerup="onHandlePointerUp"
        @pointercancel="onHandlePointerUp"
      >
        <span class="splitter__line" aria-hidden="true"></span>
      </div>

      <WorkspaceTopBar
        v-if="navKey !== 'notes'"
        :title="page.title"
        :hint="page.hint"
        :hints="page.hints"
        :search="page.search"
      />

      <main class="workspace__main">
        <slot />
      </main>
    </div>

    <EntryDrawer
      :entry="cal.drawerEntry"
      :loading="cal.drawerLoading"
      @close="cal.closeEntry"
      @save="handleSave"
      @delete="handleDelete"
      @pick-related="todoPickerVisible = true"
      @pick-note="notePickerVisible = true"
      @remove-related="handleRemoveRelated"
    />

    <AiTaskDrawer
      :task-data="ai.task"
      :loading="ai.taskLoading"
      @close="ai.closeTask"
      @cancel="ai.closeTask"
      @confirm="ai.confirmPlan"
    />

    <EntryHoverPreview
      :preview="hoverPreviewData"
      @open="cal.openEntry"
      @enter="cal.handleHoverPreviewEnter"
      @leave="cal.hideHoverPreview"
      @toggle="handlePreviewToggle"
    />

    <ListPickerModal
      v-if="ws.listPicker.visible"
      :picker="ws.listPicker"
      :lists="ws.todoLists"
      :counts="ws.pendingCountByList"
      @close="ws.closeListPicker"
      @confirm="ws.confirmImport"
    />

    <TodoPickerModal
      :visible="todoPickerVisible"
      :todos="ws.todos"
      :details="ws.todoDetails"
      @close="todoPickerVisible = false"
      @confirm="handleRelatedConfirm"
    />

    <NotePickerModal
      :visible="notePickerVisible"
      :notes="ws.notes"
      @close="notePickerVisible = false"
      @confirm="handleNotePicked"
    />

    <ImportDateModal
      :visible="importModalVisible"
      :entry="importModalEntry"
      @close="closeImportModal"
      @import="handleImportConfirm"
      @remove="handleImportRemove"
    />

    <AiPendingCard />

    <transition name="toast">
      <div v-if="ws.toast" class="toast">{{ ws.toast }}</div>
    </transition>
  </div>
</template>

<style scoped>
.app-shell {
  display: flex;
  height: 100vh;
  overflow-x: auto;
  overflow-y: hidden;
  background: var(--color-bg-page);
}

.workspace {
  position: relative;
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 900px;
  height: 100%;
}

.splitter {
  position: absolute;
  top: 0;
  left: -6px;
  z-index: 20;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 12px;
  height: 100%;
  cursor: col-resize;
  touch-action: none;
  user-select: none;
}

.splitter__line {
  width: 1px;
  height: 100%;
  background: var(--color-border);
  transition: width 0.15s ease, background 0.15s ease;
}

.splitter:hover .splitter__line,
.splitter--active .splitter__line {
  width: 3px;
  background: var(--color-brand);
}

.workspace__main {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: var(--space-16);
  min-height: 0;
  padding: var(--space-24);
  background: var(--color-bg-page);
}

.toast {
  position: fixed;
  bottom: var(--space-32);
  left: 50%;
  z-index: 90;
  padding: var(--space-9) var(--space-16);
  border-radius: var(--radius-8);
  background: rgba(31, 42, 55, 0.92);
  font-size: var(--font-size-12);
  color: var(--color-text-inverse);
  box-shadow: var(--shadow-ai);
  transform: translateX(-50%);
}

.toast-enter-active,
.toast-leave-active {
  transition:
    opacity 0.2s ease,
    transform 0.2s ease;
}

.toast-enter-from,
.toast-leave-to {
  opacity: 0;
  transform: translate(-50%, 8px);
}
</style>
