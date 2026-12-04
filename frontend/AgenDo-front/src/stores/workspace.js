import { defineStore } from 'pinia'
import {
  getWorkspaceMeta,
  getTodos,
  getNotes,
  toggleTodo as apiToggleTodo,
} from '@/api'

let toastTimer = null

export const useWorkspaceStore = defineStore('workspace', {
  state: () => ({
    loading: false,
    user: null,
    tags: [],
    tagCounts: {},
    counts: { calendar: 0, todos: 0, notes: 0 },
    todos: [],
    todoDetails: {},
    todoTags: {},
    notes: [],
    notesLoading: false,
    toast: null,
  }),

  getters: {
    noteById: (state) => (id) => state.notes.find((note) => note.id === id) || null,
  },

  actions: {
    async bootstrap() {
      await Promise.all([this.refreshMeta(), this.loadTodos(), this.loadNotes()])
    },

    async refreshMeta() {
      const data = await getWorkspaceMeta()
      this.user = data.user
      this.tags = data.tags
      this.tagCounts = data.tag_counts
      this.counts = data.nav_counts
    },

    async loadTodos({ include_completed = true } = {}) {
      this.loading = true
      try {
        const data = await getTodos({ include_completed })
        this.todos = data.entries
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
      } finally {
        this.loading = false
      }
    },

    async loadNotes() {
      this.notesLoading = true
      try {
        const data = await getNotes()
        this.notes = data.entries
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
      await this.refreshMeta()
    },

    updateNoteRevision(entry) {
      const note = this.notes.find((item) => item.id === entry.id)
      if (note) Object.assign(note, entry)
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
