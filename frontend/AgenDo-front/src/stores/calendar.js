import { defineStore } from 'pinia'
import { markRaw } from 'vue'
import {
  getCalendar,
  getEntry,
  getSidebarSummary,
  createEntry,
  updateEntry,
  deleteEntry,
  setEntryRelatedRefs,
} from '@/api'
import {
  buildMonthCells,
  toDateKey,
  formatMonthCN,
  formatDateCN,
  formatDateWithWeekday,
  parseDateKey,
  addDays,
  WEEKDAY_LABELS,
  TODAY_KEY,
  getBusinessClock,
} from '@/utils/date'
import { relatedEntries } from '@/utils/entries'

const TYPE_ORDER = { event: 0, todo: 1, note: 2 }

/** 悬浮窗关闭延时：留出从条目移到浮层的时间 */
const HOVER_HIDE_DELAY = 400
let hoverHideTimer = 0
let hoverPreviewHovered = false

export const useCalendarStore = defineStore('calendar', {
  state: () => ({
    loading: false,
    /** 上次加载失败的原因；有值时页面展示错误提示与重试入口 */
    error: null,
    /** 请求序号：快速翻页/切换筛选时丢弃过期响应 */
    loadToken: 0,
    entryToken: 0,
    summary: null,
    cursor: parseDateKey(TODAY_KEY),
    activeDate: TODAY_KEY,
    view: 'month',
    sidebarWidth: 280,
    sidebarHidden: false,
    sidebarDragging: false,
    filters: { type: null, includeCompleted: true },
    entries: [],
    details: {},
    /** 今日快照：其他页面（待办页）只读，不受日历当前月份/筛选影响 */
    todaySnapshot: { entries: [], details: {} },
    todayError: null,
    tags: [],
    entryTags: [],
    overview: null,
    navCounts: { calendar: 0, todos: 0, notes: 0 },
    drawerEntry: null,
    drawerLoading: false,
    hoverPreview: { visible: false, entry: null, x: 0, y: 0 },
  }),

  getters: {
    monthLabel: (state) => formatMonthCN(state.cursor),
    monthRange: (state) => {
      const year = state.cursor.getFullYear()
      const month = state.cursor.getMonth() + 1
      const lastDay = new Date(year, state.cursor.getMonth() + 1, 0).getDate()
      return {
        from: toDateKey(new Date(year, state.cursor.getMonth(), 1)),
        to: toDateKey(new Date(year, state.cursor.getMonth(), lastDay)),
        year,
        month,
      }
    },
    /** 日 / 周视图需要前后各多看一周，避免跨月留白 */
    fetchRange() {
      const { from, to } = this.monthRange
      return {
        from: toDateKey(addDays(parseDateKey(from), -7)),
        to: toDateKey(addDays(parseDateKey(to), 7)),
      }
    },
    viewLabel() {
      if (this.view === 'day') return formatDateWithWeekday(this.activeDate)
      if (this.view === 'week') {
        const days = this.visibleDays
        return `${formatDateCN(days[0].key)} — ${formatDateCN(days[6].key)}`
      }
      return formatMonthCN(this.cursor)
    },
    /** 日视图返回 1 天，周视图返回 7 天（周一至周日） */
    visibleDays() {
      if (this.view === 'day') {
        const date = parseDateKey(this.activeDate)
        return [
          {
            key: this.activeDate,
            day: date.getDate(),
            label: `${date.getMonth() + 1}/${date.getDate()}`,
            weekday: WEEKDAY_LABELS[(date.getDay() + 6) % 7],
            isToday: this.activeDate === TODAY_KEY,
            isOutside: false,
          },
        ]
      }
      const base = parseDateKey(this.activeDate)
      const offset = (base.getDay() + 6) % 7
      const monday = addDays(base, -offset)
      return WEEKDAY_LABELS.map((weekday, index) => {
        const date = addDays(monday, index)
        const key = toDateKey(date)
        return {
          key,
          day: date.getDate(),
          label: `${date.getMonth() + 1}/${date.getDate()}`,
          weekday,
          isToday: key === TODAY_KEY,
          isOutside: date.getMonth() !== this.cursor.getMonth(),
        }
      })
    },
    cells() {
      const { year, month } = this.monthRange
      return buildMonthCells({ year, month })
    },
    entriesByDate() {
      const map = {}
      for (const entry of this.entries) {
        const key = this.details[entry.id]?.dateKey
        if (!key) continue
        if (!map[key]) map[key] = []
        if (!map[key].some((item) => item.id === entry.id)) map[key].push(entry)
      }
      Object.values(map).forEach((list) => {
        list.sort((a, b) => {
          const orderDiff = (TYPE_ORDER[a.type] ?? 9) - (TYPE_ORDER[b.type] ?? 9)
          if (orderDiff !== 0) return orderDiff
          return (this.details[a.id]?.sortKey || '').localeCompare(this.details[b.id]?.sortKey || '')
        })
      })
      return map
    },
    listGroups() {
      const keys = Object.keys(this.entriesByDate).sort()
      return keys.map((key) => ({ dateKey: key, entries: this.entriesByDate[key] }))
    },
  },

  actions: {
    async load() {
      const token = ++this.loadToken
      this.loading = true
      try {
        const { from, to } = this.fetchRange
        const data = await getCalendar({
          from,
          to,
          type: this.filters.type,
          include_completed: this.filters.includeCompleted,
        })
        // 翻页/切筛选过快时，旧请求的响应直接丢弃
        if (token !== this.loadToken) return
        this.entries = data.entries
        this.tags = data.tags
        this.entryTags = data.entry_tags
        this.overview = data.overview
        this.navCounts = data.nav_counts
        this.details = this.buildDetails(data)
        this.error = null
      } catch (error) {
        // 保留上一次成功加载的数据，仅提示失败，避免日历被瞬时清空
        if (token === this.loadToken) this.error = error?.message || '加载日程失败，请重试'
      } finally {
        if (token === this.loadToken) this.loading = false
      }
    },

    buildDetails(data) {
      const details = {}
      const events = new Map(data.calendar_event_details.map((item) => [item.entry_id, item]))
      const todos = new Map(data.todo_details.map((item) => [item.entry_id, item]))
      const notes = new Map(data.note_details.map((item) => [item.entry_id, item]))
      const tagsByEntry = data.entry_tags.reduce((acc, relation) => {
        const tag = data.tags.find((item) => item.id === relation.tag_id)
        if (!tag) return acc
        if (!acc[relation.entry_id]) acc[relation.entry_id] = []
        acc[relation.entry_id].push(tag)
        return acc
      }, {})

      for (const entry of data.entries) {
        if (entry.type === 'event') {
          const detail = events.get(entry.id)
          details[entry.id] = {
            ...detail,
            dateKey: detail?.start_at?.slice(0, 10) || '',
            sortKey: detail?.start_at || '',
          }
        } else if (entry.type === 'todo') {
          const detail = todos.get(entry.id)
          details[entry.id] = {
            ...detail,
            dateKey: detail?.due_at?.slice(0, 10) || '',
            sortKey: detail?.due_at || '',
          }
        } else {
          const detail = notes.get(entry.id)
          details[entry.id] = {
            ...detail,
            dateKey: entry.created_at.slice(0, 10),
            sortKey: entry.created_at,
          }
        }
        details[entry.id].tags = tagsByEntry[entry.id] || []
      }
      return details
    },

    async loadSummary() {
      this.summary = await getSidebarSummary()
    },

    /** 数据变更（增删改）后统一刷新：日历条目 + 侧栏简报 summary，避免简报停留在旧值 */
    async refreshAfterMutation() {
      await Promise.all([this.load(), this.loadSummary()])
    },

    /** 单独读取今天的条目，避免复用其他月份或筛选后的日历缓存 */
    async loadToday() {
      this.todayError = null
      try {
        const data = await getCalendar({ from: TODAY_KEY, to: TODAY_KEY, include_completed: true })
        this.todaySnapshot = { entries: data.entries, details: this.buildDetails(data) }
      } catch (failure) {
        // 保留上次成功的数据，仅记录错误，避免读取失败被当成「今天没有日程」
        this.todayError = failure?.message || '暂时无法读取今日日程'
      }
    },

    setView(view) {
      this.view = view
      if (view === 'day' || view === 'week') {
        const monthKey = toDateKey(this.cursor).slice(0, 7)
        if (!this.activeDate.startsWith(monthKey)) {
          this.activeDate = `${monthKey}-01`
        }
      }
    },

    setType(type) {
      this.filters.type = type
      return this.load()
    },

    toggleIncludeCompleted() {
      this.filters.includeCompleted = !this.filters.includeCompleted
      return this.load()
    },

    clearFilters() {
      this.filters.type = null
      return this.load()
    },

    /** 往前 / 往后翻页：月视图按月，周视图按周，日视图按天 */
    async shift(offset) {
      if (this.view === 'week' || this.view === 'day') {
        const step = this.view === 'week' ? offset * 7 : offset
        this.activeDate = toDateKey(addDays(parseDateKey(this.activeDate), step))
        const next = parseDateKey(this.activeDate)
        this.cursor = new Date(next.getFullYear(), next.getMonth(), 1)
      } else {
        this.cursor = new Date(this.cursor.getFullYear(), this.cursor.getMonth() + offset, 1)
      }
      await this.load()
    },

    async shiftMonth(offset) {
      await this.shift(offset)
    },

    async goToday() {
      this.activeDate = TODAY_KEY
      this.cursor = parseDateKey(TODAY_KEY)
      await this.load()
    },

    /** 打开新建草稿（日程 / 待办 / 笔记） */
    openDraft({ type = 'event', dateKey = TODAY_KEY, hour } = {}) {
      this.hoverPreview.visible = false
      // 未指定小时时（侧边栏/工具栏/月格新建），开始时间取当前实时时分；
      // 显式传入 hour 时（从日历时间格子点击）保持整点对齐
      let startH, startM, endH, endM
      if (hour === undefined) {
        const { hour: nowH, minute: nowM } = getBusinessClock(new Date())
        startH = String(nowH).padStart(2, '0')
        startM = String(nowM).padStart(2, '0')
        // 结束 = 开始 + 1 小时，跨天则收敛到当天 23:59
        const endTotal = Math.min(nowH * 60 + nowM + 60, 23 * 60 + 59)
        endH = String(Math.floor(endTotal / 60)).padStart(2, '0')
        endM = String(endTotal % 60).padStart(2, '0')
      } else {
        startH = String(Math.min(23, Math.max(0, hour))).padStart(2, '0')
        startM = '00'
        endH = String(Math.min(23, Math.max(0, hour) + 1)).padStart(2, '0')
        endM = '00'
      }
      this.drawerEntry = {
        id: 'draft',
        user_id: 'user-1',
        type,
        title: '',
        description: '',
        completion_status: type === 'todo' ? 'pending' : null,
        tags: [],
        linked_notes: [],
        detail:
          type === 'todo'
            ? { due_at: `${dateKey}T18:00:00+08:00`, completed_at: null }
            : {
                start_at: `${dateKey}T${startH}:${startM}:00+08:00`,
                end_at: `${dateKey}T${endH}:${endM}:00+08:00`,
                is_all_day: false,
                recurrence_rule: null,
                reminder_minutes: 15,
              },
      }
    },

    async openEntry(entryId) {
      const token = ++this.entryToken
      this.drawerLoading = true
      this.hoverPreview.visible = false
      try {
        const entry = await getEntry(entryId)
        if (token !== this.entryToken) return
        this.drawerEntry = entry
      } finally {
        if (token === this.entryToken) this.drawerLoading = false
      }
    },

    /** 保存抽屉中打开的修订版本。 */
    async saveEntry(payload) {
      const entry = this.drawerEntry
      if (!entry) return
      const title = (payload?.title || entry.title || '').trim() || '未命名条目'
      const description = payload?.description ?? entry.description ?? ''
      const justCreated = entry.id === 'draft'
      if (justCreated) {
        const created = await createEntry({ type: entry.type, title, description, detail: payload?.detail ?? entry.detail, key: payload?.key })
        // 创建成功后立刻改用真实 id：后续关联/状态更新失败时，重试走编辑路径，不会重复创建
        Object.assign(entry, { id: created.id, revision: created.revision })
      } else {
        const saved = await updateEntry(entry.id, {
          title,
          description,
          completion_status: payload?.completionStatus,
          priority: payload?.priority,
          detail: payload?.detail ?? entry.detail,
          revision: payload?.revision ?? entry.revision,
          scope: payload?.scope,
        })
        // 系列修改接口只返回 revision；普通条目重新读取后拿到最新修订号，供失败重试使用
        entry.revision = saved?.revision ?? String(Number(entry.revision || 0) + 1)
      }
      if (entry.related_refs?.length && !entry.relatedApplied) {
        await setEntryRelatedRefs(entry.id, entry.related_refs)
        entry.relatedApplied = true
      }
      if (justCreated && entry.type === 'todo' && payload?.completionStatus === 'completed') {
        await updateEntry(entry.id, { completion_status: 'completed', revision: entry.revision })
      }
      if (this.drawerEntry === entry) this.closeEntry()
      await this.refreshAfterMutation()
    },

    async removeEntry(id, scope, revision) {
      const entry = this.drawerEntry
      await deleteEntry(id, revision ?? (entry?.id === id ? entry.revision : undefined), scope)
      if (this.drawerEntry === entry && entry?.id === id) this.closeEntry()
      await this.refreshAfterMutation()
    },

    closeEntry() {
      this.drawerEntry = null
    },

    showHoverPreview(entry, event) {
      this.cancelHideHoverPreview()
      hoverPreviewHovered = false
      const detail = this.details[entry.id] || null
      const dayKey = detail?.dateKey
      const related = relatedEntries(this.entriesByDate[dayKey] || [], entry.id).map((item) => ({
        entry: item,
        detail: this.details[item.id] || null,
      }))

      // 以被悬浮条目为锚点：优先右侧、空间不足翻左侧，纵向按视口收敛
      const HOVER_PREVIEW_WIDTH = 196
      const HOVER_PREVIEW_HEIGHT = 190
      const GAP = 10
      const MARGIN = 12
      const anchorEl = event?.currentTarget || event?.target || null
      const anchor = anchorEl?.getBoundingClientRect?.()
      const pointerX = Number.isFinite(event?.clientX) ? event.clientX : MARGIN
      const pointerY = Number.isFinite(event?.clientY) ? event.clientY : MARGIN
      const anchorLeft = anchor?.left ?? pointerX
      const anchorRight = anchor?.right ?? pointerX
      const anchorTop = anchor?.top ?? pointerY
      const anchorBottom = anchor?.bottom ?? pointerY
      const viewportWidth = window.innerWidth
      const viewportHeight = window.innerHeight

      let x = anchorRight + GAP
      if (x + HOVER_PREVIEW_WIDTH + MARGIN > viewportWidth) {
        x = anchorLeft - HOVER_PREVIEW_WIDTH - GAP
      }
      x = Math.max(MARGIN, Math.min(x, viewportWidth - HOVER_PREVIEW_WIDTH - MARGIN))

      let y = anchorTop - 6
      if (y + HOVER_PREVIEW_HEIGHT + MARGIN > viewportHeight) {
        y = anchorBottom - HOVER_PREVIEW_HEIGHT
      }
      y = Math.max(MARGIN, Math.min(y, viewportHeight - HOVER_PREVIEW_HEIGHT - MARGIN))

      this.hoverPreview = {
        visible: true,
        entry,
        detail,
        related,
        x,
        y,
        anchorEl: anchorEl ? markRaw(anchorEl) : null,
      }
    },

    hideHoverPreview() {
      this.cancelHideHoverPreview()
      hoverPreviewHovered = false
      this.hoverPreview.visible = false
    },

    handleHoverPreviewEnter() {
      hoverPreviewHovered = true
      this.cancelHideHoverPreview()
    },

    scheduleHideHoverPreview() {
      this.cancelHideHoverPreview()
      hoverHideTimer = setTimeout(() => {
        if (!hoverPreviewHovered) this.hoverPreview.visible = false
      }, HOVER_HIDE_DELAY)
    },

    cancelHideHoverPreview() {
      clearTimeout(hoverHideTimer)
      hoverHideTimer = 0
    },
  },
})
