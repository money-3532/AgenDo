import { defineStore } from 'pinia'
import {
  createEntry,
  getCurrentUser,
  getWorkspaceMeta,
  getTodos,
  getNotes,
  setEntryRelatedRefs,
  toggleTodo as apiToggleTodo,
  logout as apiLogout,
} from '@/api'
import { useCalendarStore } from '@/stores/calendar'

let toastTimer = null

export const useWorkspaceStore = defineStore('workspace', {
  state: () => ({
    loading: false,
    /** Cookie 由浏览器持有，session 只记录当前账号，登录态在刷新后由后端确认 */
    session: null,
    user: null,
    tags: [],
    tagCounts: {},
    counts: { calendar: 0, todos: 0, notes: 0 },
    todoLists: [],
    todoLinks: [],
    todos: [],
    todoDetails: {},
    todoTags: {},
    todosError: '',
    notes: [],
    // 初值 true：首屏在 bootstrap 触发 loadNotes 前先显示「正在打开」，避免闪一下「还没有笔记」
    notesLoading: true,
    notesError: '',
    importing: false,
    listPicker: { visible: false, noteId: null, noteTitle: '', tasks: [], defaultListId: 'list-work' },
    toast: null,
  }),

  getters: {
    isAuthenticated: (state) => Boolean(state.session),
    csrfToken: (state) => state.session?.csrfToken || null,
    noteById: (state) => (id) => state.notes.find((note) => note.id === id) || null,
    pendingCountByList: (state) => {
      const counts = {}
      for (const list of state.todoLists) counts[list.id] = 0
      for (const link of state.todoLinks) {
        const entry = state.todos.find((item) => item.id === link.entry_id)
        if (!entry || entry.completion_status === 'completed') continue
        counts[link.todo_list_id] = (counts[link.todo_list_id] || 0) + 1
      }
      return counts
    },
  },

  actions: {
    setAuth({ user = null, csrfToken = null, expiresAt = null } = {}) {
      this.user = user
      this.session = user ? { user, csrfToken, expiresAt } : null
    },

    clearSession() {
      this.user = null
      this.session = null
    },

    async restoreSession() {
      try {
        const user = await getCurrentUser()
        this.setAuth({ user })
      } catch (failure) {
        // 仅认证失败视为未登录；网络或服务端异常时保留当前状态，避免误清有效会话
        if (failure?.status === 401 || failure?.status === 403) this.clearSession()
      }
    },

    /** 退出登录：只有服务端确认后才清理本地状态，否则刷新页面会重新登录 */
    async logout() {
      try {
        await apiLogout()
      } catch (failure) {
        if (failure?.status !== 401) {
          this.showToast('退出失败，请稍后重试')
          return false
        }
      }
      this.clearSession()
      return true
    },

    async bootstrap() {
      await Promise.all([this.refreshMeta(), this.loadTodos(), this.loadNotes()])
    },

    async refreshMeta() {
      const data = await getWorkspaceMeta()
      this.user = data.user
      this.tags = data.tags
      this.tagCounts = data.tag_counts
      this.counts = data.nav_counts
      this.todoLists = [...data.todo_lists].sort((a, b) => a.sort_order - b.sort_order)
    },

    async loadTodos({ include_completed = true } = {}) {
      this.loading = true
      this.todosError = ''
      try {
        const data = await getTodos({ include_completed })
        this.todos = data.entries
        this.todoLists = [...data.todo_lists].sort((a, b) => a.sort_order - b.sort_order)
        this.todoLinks = data.todo_list_items
        this.todoDetails = Object.fromEntries(data.todo_details.map((detail) => [detail.entry_id, detail]))
        const tagsByEntry = {}
        for (const relation of data.entry_tags) {
          const tag = data.tags.find((item) => item.id === relation.tag_id)
          if (!tag) continue
          if (!tagsByEntry[relation.entry_id]) tagsByEntry[relation.entry_id] = []
          tagsByEntry[relation.entry_id].push(tag)
        }
        this.todoTags = tagsByEntry
        this.tags = data.tags
      } catch (failure) {
        // 保留已有列表，仅记录错误，避免读取失败被当成「没有待办」
        this.todosError = failure?.message || '暂时无法读取待办'
      } finally {
        this.loading = false
      }
    },

    async loadNotes() {
      this.notesLoading = true
      this.notesError = ''
      try {
        const data = await getNotes()
        this.notes = data.entries
      } catch (failure) {
        // 保留已有笔记，仅记录错误，避免读取失败被当成「还没有笔记」
        this.notesError = failure?.message || '暂时无法读取笔记'
      } finally {
        this.notesLoading = false
      }
    },

    async toggleTodo(entryId) {
      const entry = this.todos.find((item) => item.id === entryId)
      if (!entry) return
      const next = entry.completion_status === 'pending'
      const { entry: updated } = await apiToggleTodo(entryId, next, entry.revision)
      Object.assign(entry, updated)
      this.todoDetails[entryId] = updated.detail
      // 待办完成状态会影响侧栏简报的待办进度，同步刷新简报
      await Promise.all([this.refreshMeta(), useCalendarStore().loadSummary()])
    },

    updateNoteRevision(entry) {
      const note = this.notes.find((item) => item.id === entry.id)
      if (note) Object.assign(note, entry)
    },

    openListPicker({ noteId = null, noteTitle = '', tasks = [], defaultListId = 'list-work' }) {
      this.listPicker = { visible: true, noteId, noteTitle, tasks, defaultListId }
    },

    closeListPicker() {
      this.listPicker.visible = false
    },

    async confirmImport(listId) {
      if (this.importing) return
      const { tasks, noteId } = this.listPicker
      const normalized = tasks.map((task) => ({
        title: String(task.title ?? task.text ?? task.content ?? task).trim(),
        checked: Boolean(task.checked),
      })).filter((task) => task.title)
      if (!normalized.length) {
        this.showToast('没有可导入的任务')
        return
      }
      const list = this.todoLists.find((item) => item.id === listId)
      // 同一弹窗内记录已创建的任务：创建/关联失败后重试时只补做未完成的步骤，避免重复创建
      if (!this.listPicker.imported) this.listPicker.imported = []
      const imported = this.listPicker.imported
      this.importing = true
      try {
        for (let index = 0; index < normalized.length; index += 1) {
          const task = normalized[index]
          let record = imported[index]
          if (!record) {
            record = { entry: await createEntry({ type: 'todo', title: task.title, detail: {} }) }
            imported[index] = record
          }
          if (task.checked && !record.completed) {
            const { entry } = await apiToggleTodo(record.entry.id, true, record.entry.revision)
            record.entry = entry
            record.completed = true
          }
          if (noteId && !record.linked) {
            try {
              await setEntryRelatedRefs(record.entry.id, [{ id: noteId }])
              record.linked = true
              record.linkFailed = false
            } catch {
              // 待办已创建，关联失败单独计数，不阻断其余任务导入
              record.linkFailed = true
            }
          }
        }
      } catch (failure) {
        this.showToast(failure?.message || '导入失败，请重试')
        return
      } finally {
        this.importing = false
      }
      const linkFailed = imported.filter((record) => record?.linkFailed && !record.linked).length
      this.listPicker.visible = false
      await Promise.all([this.loadTodos(), this.refreshMeta()])
      this.showToast(
        linkFailed
          ? `已导入 ${normalized.length} 个任务到「${list?.name || '清单'}」，其中 ${linkFailed} 个未能关联笔记`
          : `已导入 ${normalized.length} 个任务到「${list?.name || '清单'}」`,
      )
    },

    showToast(text) {
      this.toast = text
      clearTimeout(toastTimer)
      toastTimer = setTimeout(() => {
        this.toast = null
      }, 2400)
    },
  },
})
