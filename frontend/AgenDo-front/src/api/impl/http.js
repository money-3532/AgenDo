/**
 * http 取数实现：严格按 docs/api/Agendo_Backend_API.md 的契约调用后端。
 *
 * - 三类资源独立：/todos、/calendar/occurrences（或 /calendar/events）、/notes
 * - 所有更新都必须带 revision（过时会返回 409 REVISION_CONFLICT）
 * - 待办状态走 POST /todos/{id}/state，不是 PATCH
 * - 关联条目走 /relations（API-35~37）
 *
 * 默认不启用；把 VITE_API_MODE 设为 http 才会走这里。
 */
import {
  request,
  fetchAllPages,
  login as httpLogin,
  fetchSession as httpFetchSession,
  logout as httpLogout,
  ApiError,
} from '../http'
import {
  sessionToUser,
  todoToView,
  eventToView,
  noteToView,
  noteFromView,
  recurrenceFromRule,
  PRIORITY_TO_API,
  splitDateTime,
  actionFromCompleted,
} from '../mappers'
import { assemble } from '../assemble'
import { TODAY_KEY, formatDateCN, toDateKey } from '@/utils/date'
import {
  ai_tasks,
  ai_task_steps,
  ai_task_changes,
  ai_pending_tasks,
  ai_queued_tasks,
  ai_messages,
} from '../mock/agendo'

const ALL_LIST = { id: 'all', name: '全部待办', color: '#4B719C', icon: 'folder', sort_order: 1 }

const REF_TYPE = { todo: 'TODO', event: 'CALENDAR_EVENT', note: 'NOTE' }
const DELETE_PATH = { todo: '/todos', event: '/calendar/events', note: '/notes' }

/** 会话 --------------------------------------------------------------- */

export const login = async ({ username, password } = {}) => {
  if (!username || !password) throw new Error('请输入登录名和密码')
  const session = await httpLogin(username, password)
  resetLocalState()
  return {
    user: sessionToUser(session),
    csrfToken: session.csrfToken,
    expiresAt: session.expiresAt,
  }
}

export const fetchSession = async () => {
  try {
    const session = await httpFetchSession()
    return {
      user: sessionToUser(session),
      csrfToken: session.csrfToken,
      expiresAt: session.expiresAt,
    }
  } catch (error) {
    resetLocalState()
    throw error
  }
}

export const logout = async () => {
  // 退出前先把还没回写的笔记块提交掉
  await flushPendingNotes()
  try {
    await httpLogout()
  } finally {
    resetLocalState()
  }
}

/** 通用工具 ----------------------------------------------------------- */

/** 抽屉里的富文本是 HTML，后端描述字段只收纯文本 */
const plainText = (value) =>
  String(value ?? '')
    .replace(/<br\s*\/?>/gi, '\n')
    .replace(/<[^>]*>/g, '')
    .replace(/&nbsp;/g, ' ')
    .trim()

const deadlineOf = (iso) => {
  const { date, time } = splitDateTime(iso)
  if (!date) return null
  return time && time !== '00:00'
    ? { type: 'DATETIME', date, time }
    : { type: 'DATE', date }
}

const reminderOf = (minutes) =>
  !minutes ? { type: 'NONE' } : { type: 'BEFORE_MINUTES', value: Number(minutes) }

const monthRange = () => {
  const now = new Date()
  return {
    from: toDateKey(new Date(now.getFullYear(), now.getMonth(), 1)),
    to: toDateKey(new Date(now.getFullYear(), now.getMonth() + 1, 1)),
  }
}

const normalizeEvent = (dto) => {
  if (dto?.id) return dto
  const id = dto?.seriesId && dto?.occurrenceNo ? `${dto.seriesId}#${dto.occurrenceNo}` : ''
  return { ...dto, id }
}

const refFromApi = (type) =>
  ({ TODO: 'todo', CALENDAR_EVENT: 'event', CALENDAR_SERIES: 'event', NOTE: 'note' })[type] || ''

const refKey = (ref) => `${ref.type}:${ref.id}`

/** 本地缓存：列表拿不到 relation，详情与重复日程实例都靠它补齐 */
const eventCache = new Map()
const noteCache = new Map()
const blockOwners = new Map()
const noteSaveTimers = new Map()

/** 登录 / 登出时清空会话级缓存，避免换账号后读到上一个账号的数据 */
const resetLocalState = () => {
  eventCache.clear()
  noteCache.clear()
  blockOwners.clear()
  for (const timer of noteSaveTimers.values()) clearTimeout(timer)
  noteSaveTimers.clear()
  localImports.clear()
}

/** 后端没有「导入到日程 / 导入到待办」的端点；用会话内标记承载，刷新后以服务端为准 */
const localImports = new Map()
const importsOf = (id) => {
  if (!localImports.has(id)) localImports.set(id, { dates: new Set(), inTodos: false })
  return localImports.get(id)
}
const applyImports = (entry) => {
  const state = localImports.get(entry.id)
  return {
    ...entry,
    imported_dates: state ? [...state.dates].sort() : [],
    imported_to_todos: state?.inTodos || false,
  }
}

/** 实体映射 ----------------------------------------------------------- */

const toEventEntity = (dto) => {
  const normalized = normalizeEvent(dto)
  if (normalized.id) eventCache.set(normalized.id, normalized)
  return eventToView(normalized)
}

const toTodoEntity = (dto) => {
  const view = todoToView(dto)
  return { ...view.entry, detail: view.todo_detail }
}

const toNoteEntity = (dto) => {
  const view = noteToView(dto)
  return { entry: view.entry, note_detail: view.note_detail, blocks: view.blocks }
}

const cacheNote = (view) => {
  noteCache.set(view.entry.id, {
    revision: view.entry.version,
    title: view.entry.title,
    blocks: view.blocks,
  })
  for (const block of view.blocks) blockOwners.set(block.id, view.entry.id)
}

/** 关联条目 ----------------------------------------------------------- */

const fetchRelationEntries = (apiType, id) =>
  fetchAllPages('/relations', { query: { type: apiType, id: String(id) } })

const otherEndpoint = (relation, apiType, id) => {
  const leftIsSelf = relation.left.type === apiType && String(relation.left.id) === String(id)
  return leftIsSelf ? relation.right : relation.left
}

const fetchRelatedRefs = async (apiType, id) => {
  const refs = []
  for (const item of await fetchRelationEntries(apiType, id)) {
    const other = otherEndpoint(item.relation, apiType, id)
    const type = refFromApi(other.type)
    if (type) refs.push({ type, id: String(other.id) })
  }
  return refs
}

export const setEntryRelatedRefs = async (id, refs = [], type = 'event') => {
  const leftType = REF_TYPE[type]
  if (!leftType) return { id, related_refs: refs }
  const existing = new Map()
  for (const item of await fetchRelationEntries(leftType, id)) {
    const other = otherEndpoint(item.relation, leftType, id)
    existing.set(refKey({ type: refFromApi(other.type), id: String(other.id) }), item.relation.id)
  }
  const wanted = refs.filter((ref) => REF_TYPE[ref.type])
  await Promise.all(
    wanted.map((ref) => {
      if (existing.has(refKey(ref))) return null
      return request('POST', '/relations', {
        body: {
          left: { type: leftType, id: String(id) },
          right: { type: REF_TYPE[ref.type], id: String(ref.id) },
        },
      })
    }),
  )
  const wantedKeys = new Set(wanted.map(refKey))
  await Promise.all(
    [...existing.entries()]
      .filter(([key]) => !wantedKeys.has(key))
      .map(([, relationId]) => request('DELETE', `/relations/${encodeURIComponent(relationId)}`)),
  )
  return { id, related_refs: wanted.map((ref) => ({ type: ref.type, id: ref.id })) }
}

/** 日程 --------------------------------------------------------------- */

export const getCalendar = async ({ from, to, type = null } = {}) => {
  const range = from && to ? { from, to } : monthRange()
  const [eventDtos, todoDtos, noteDtos] = await Promise.all([
    fetchAllPages('/calendar/occurrences', { query: range }),
    fetchAllPages('/todos', { query: { includeCompleted: true } }),
    fetchAllPages('/notes'),
  ])

  const eventViews = eventDtos.map(toEventEntity)
  const todoEntities = todoDtos.map(toTodoEntity)
  const noteEntities = noteDtos.map(toNoteEntity)

  const inRange = (id) => [...(localImports.get(id)?.dates || [])].some((day) => day >= range.from && day < range.to)
  const importedTodos = todoEntities.filter((entry) => inRange(entry.id))
  const importedNotes = noteEntities.filter((entity) => inRange(entity.entry.id))

  const entries = [
    ...eventViews.map((view) => applyImports(view.entry)),
    ...importedTodos.map(applyImports),
    ...importedNotes.map((entity) => applyImports(entity.entry)),
  ].filter((entry) => !type || entry.type === type)

  return assemble(
    {
      entries,
      calendar_event_details: eventViews.map((view) => view.calendar_event_detail),
      todo_details: importedTodos.map((entity) => entity.detail),
      note_details: importedNotes.map((entity) => entity.note_detail),
    },
    range,
  )
}

const resolveType = async (id) => {
  if (eventCache.has(id)) return 'event'
  if (noteCache.has(id)) return 'note'
  const attempts = [
    ['event', `/calendar/events/${encodeURIComponent(id)}`],
    ['todo', `/todos/${encodeURIComponent(id)}`],
    ['note', `/notes/${encodeURIComponent(id)}`],
  ]
  for (const [type, path] of attempts) {
    try {
      await request('GET', path)
      return type
    } catch {
      /* 继续尝试下一个资源 */
    }
  }
  return null
}

export const getEntry = async (id, type = null) => {
  const resolved = type || (await resolveType(id))
  if (resolved === 'event') {
    const dto = eventCache.get(id) || (await request('GET', `/calendar/events/${encodeURIComponent(id)}`))
    const view = toEventEntity(dto)
    return {
      ...view.entry,
      detail: view.calendar_event_detail,
      related_refs: await fetchRelatedRefs('CALENDAR_EVENT', id),
      linked_notes: [],
    }
  }
  if (resolved === 'todo') {
    const view = todoToView(await request('GET', `/todos/${encodeURIComponent(id)}`))
    return {
      ...view.entry,
      detail: view.todo_detail,
      related_refs: await fetchRelatedRefs('TODO', id),
      linked_notes: [],
    }
  }
  if (resolved === 'note') {
    const view = toNoteEntity(await request('GET', `/notes/${encodeURIComponent(id)}`))
    cacheNote(view)
    return {
      ...view.entry,
      detail: view.note_detail,
      related_refs: await fetchRelatedRefs('NOTE', id),
      linked_notes: [],
    }
  }
  throw new ApiError({ status: 404, code: 'RESOURCE_NOT_FOUND' })
}

/** 查询与某个条目相关的事项（笔记页「相关日程 / 相关待办」使用） */
export const getRelatedEntries = async (id, type = 'note') => {
  const apiType = REF_TYPE[type]
  if (!apiType) return []
  const rows = []
  for (const ref of await fetchRelatedRefs(apiType, id)) {
    if (ref.type === 'todo') {
      const view = todoToView(await request('GET', `/todos/${encodeURIComponent(ref.id)}`))
      rows.push({ ...view.entry, detail: view.todo_detail })
    } else if (ref.type === 'event') {
      const dto = eventCache.get(ref.id) || (await request('GET', `/calendar/events/${encodeURIComponent(ref.id)}`))
      const view = toEventEntity(dto)
      rows.push({ ...view.entry, detail: view.calendar_event_detail })
    }
  }
  return rows
}

/** 创建 --------------------------------------------------------------- */

export const createEntry = async ({ type = 'event', title, description = '', detail = {}, related_refs = [] } = {}) => {
  const text = plainText(description)
  if (type === 'todo') {
    const dto = await request('POST', '/todos', {
      idempotent: true,
      body: {
        title,
        description: text || null,
        deadline: deadlineOf(detail.due_at),
        priority: PRIORITY_TO_API[detail.priority] || 'NORMAL',
        reminder: { mode: 'ENABLED' },
      },
    })
    const view = todoToView(dto)
    if (related_refs.length) await setEntryRelatedRefs(view.entry.id, related_refs, 'todo')
    return { ...view.entry, detail: view.todo_detail, related_refs }
  }
  if (type === 'note') {
    const dto = await request('POST', '/notes', {
      body: { title, body: text ? [{ type: 'PARAGRAPH', runs: [{ text }] }] : [] },
    })
    const view = toNoteEntity(dto)
    cacheNote(view)
    return { ...view.entry, detail: view.note_detail, related_refs }
  }
  const start = splitDateTime(detail.start_at)
  const end = splitDateTime(detail.end_at)
  const allDay = Boolean(detail.is_all_day)
  const payload = {
    title,
    date: start.date || TODAY_KEY,
    allDay,
    startTime: allDay ? null : start.time || '09:00',
    endTime: allDay ? null : end.time || start.time || '10:00',
    description: text || null,
    location: detail.location ?? null,
    recurrence: recurrenceFromRule(detail.recurrence_rule),
    reminder: reminderOf(detail.reminder_minutes),
  }
  const dto = await request('POST', '/calendar/events', { idempotent: true, body: payload })
  const view = toEventEntity(dto)
  if (related_refs.length) await setEntryRelatedRefs(view.entry.id, related_refs, 'event')
  return { ...view.entry, detail: view.calendar_event_detail, related_refs }
}

/** 更新 --------------------------------------------------------------- */

const updateTodo = async (id, patch) => {
  const detail = patch.detail || {}
  const body = { revision: String(patch.revision ?? 1) }
  if (patch.title !== undefined) body.title = patch.title
  if (patch.description !== undefined) body.description = plainText(patch.description) || null
  if (detail.due_at !== undefined) body.deadline = deadlineOf(detail.due_at)
  const priority = detail.priority ?? patch.priority
  if (priority !== undefined) body.priority = PRIORITY_TO_API[priority] || 'NORMAL'

  let dto = await request('PATCH', `/todos/${encodeURIComponent(id)}`, { body })
  const target = patch.completion_status === 'completed' ? 'COMPLETED' : 'OPEN'
  if (patch.completion_status !== undefined && dto.status !== target) {
    dto = await request('POST', `/todos/${encodeURIComponent(id)}/state`, {
      body: {
        revision: String(dto.revision),
        action: actionFromCompleted(patch.completion_status === 'completed'),
      },
    })
  }
  const view = todoToView(dto)
  return {
    ...view.entry,
    detail: view.todo_detail,
    related_refs: patch.related_refs || [],
  }
}

const updateEvent = async (id, patch) => {
  const detail = patch.detail || {}
  const body = { revision: String(patch.revision ?? 1) }
  if (patch.title !== undefined) body.title = patch.title
  if (patch.description !== undefined) body.description = plainText(patch.description) || null
  const start = splitDateTime(detail.start_at)
  if (start.date) body.date = start.date
  if (detail.is_all_day !== undefined) body.allDay = Boolean(detail.is_all_day)
  if (start.date && detail.is_all_day !== true) {
    body.startTime = start.time || null
    body.endTime = splitDateTime(detail.end_at).time || null
  }
  if (detail.reminder_minutes !== undefined) body.reminder = reminderOf(detail.reminder_minutes)
  if (detail.location !== undefined) body.location = detail.location

  const dto = await request('PATCH', `/calendar/events/${encodeURIComponent(id)}`, { body })
  const view = toEventEntity(dto)
  return {
    ...view.entry,
    detail: view.calendar_event_detail,
    related_refs: patch.related_refs || [],
  }
}

const updateNote = async (id, patch) => {
  const cache = noteCache.get(id)
  // 取消该笔记的防抖保存，避免用旧 revision 覆盖刚提交的整篇内容
  const pending = noteSaveTimers.get(id)
  if (pending) {
    clearTimeout(pending)
    noteSaveTimers.delete(id)
  }
  const body = { revision: String(cache?.revision ?? patch.revision ?? 1) }
  if (patch.title !== undefined) body.title = patch.title
  if (patch.description !== undefined) {
    const text = plainText(patch.description)
    body.body = text ? [{ type: 'PARAGRAPH', runs: [{ text }] }] : []
  } else if (cache) {
    body.body = noteFromView({ id, title: cache.title, version: cache.revision }, cache.blocks).body
  }

  const dto = await request('PATCH', `/notes/${encodeURIComponent(id)}`, { body })
  const view = toNoteEntity(dto)
  cacheNote(view)
  return {
    ...view.entry,
    detail: view.note_detail,
    related_refs: patch.related_refs || [],
  }
}

export const updateEntry = (id, patch = {}) => {
  if (patch.type === 'todo') return updateTodo(id, patch)
  if (patch.type === 'event') return updateEvent(id, patch)
  if (patch.type === 'note') return updateNote(id, patch)
  return Promise.reject(new ApiError({ code: 'INVALID_REQUEST', message: '缺少条目类型' }))
}

/** POST /todos/{id}/state */
export const toggleTodo = async (entryId, completed, revision = null) => {
  let baseRevision = revision
  if (!baseRevision) {
    baseRevision = (await request('GET', `/todos/${encodeURIComponent(entryId)}`)).revision
  }
  const dto = await request('POST', `/todos/${encodeURIComponent(entryId)}/state`, {
    body: { revision: String(baseRevision), action: actionFromCompleted(completed) },
  })
  return { entry: todoToView(dto).entry }
}

/** 删除 --------------------------------------------------------------- */

export const deleteEntry = (id, type = 'event') => {
  const base = DELETE_PATH[type]
  if (!base) return Promise.reject(new ApiError({ code: 'INVALID_REQUEST', message: '缺少条目类型' }))
  return request('DELETE', `${base}/${encodeURIComponent(id)}`).then(() => ({ id }))
}

/** 导入到日程 / 待办中心（后端暂无契约，仅会话内生效） ---------------- */

export const importToCalendar = (id, dateKey) => {
  const state = importsOf(id)
  state.dates.add(dateKey)
  return Promise.resolve({ id, imported_dates: [...state.dates].sort() })
}

export const removeFromCalendar = (id, dateKey) => {
  const state = importsOf(id)
  state.dates.delete(dateKey)
  return Promise.resolve({ id, imported_dates: [...state.dates].sort() })
}

export const importToTodos = (id) => {
  importsOf(id).inTodos = true
  return Promise.resolve({ id, imported_to_todos: true })
}

export const removeFromTodos = (id) => {
  importsOf(id).inTodos = false
  return Promise.resolve({ id, imported_to_todos: false })
}

/** 列表 --------------------------------------------------------------- */

export const getTodos = async ({ include_completed = true } = {}) => {
  const views = (await fetchAllPages('/todos', { query: { includeCompleted: include_completed } })).map(toTodoEntity)
  const entries = views.map(applyImports)
  return {
    entries,
    todo_details: entries.map((entry) => entry.detail),
    todo_lists: [ALL_LIST],
    todo_list_items: entries.map((entry, index) => ({
      todo_list_id: ALL_LIST.id,
      entry_id: entry.id,
      sort_order: index + 1,
    })),
  }
}

export const importTasksToList = async ({ note_id = null, tasks = [] } = {}) => {
  const created = []
  for (const task of tasks) {
    const title = plainText(task.content)
    if (!title) continue
    const dto = await request('POST', '/todos', {
      idempotent: true,
      body: {
        title,
        description: null,
        priority: 'NORMAL',
        reminder: { mode: 'ENABLED' },
        // 从笔记任务块导入时建立待办–备忘关系，笔记页据此展示「相关待办」
        links: note_id ? [{ type: 'NOTE', id: String(note_id) }] : [],
      },
    })
    created.push({ id: String(dto.id), title })
  }
  return { created }
}

export const getNotes = async () => {
  const views = (await fetchAllPages('/notes')).map(toNoteEntity)
  views.forEach(cacheNote)
  return {
    entries: views.map((view) => applyImports({ ...view.entry, detail: view.note_detail })),
    note_blocks: views.flatMap((view) => view.blocks),
  }
}

/** 笔记块：后端是整篇 Note 覆盖，这里先改缓存，再防抖回写整篇 */
const saveNoteBody = async (noteId) => {
  const cache = noteCache.get(noteId)
  if (!cache) return
  const dto = await request('PATCH', `/notes/${encodeURIComponent(noteId)}`, {
    body: {
      revision: String(cache.revision),
      title: cache.title,
      body: noteFromView({ id: noteId, title: cache.title, version: cache.revision }, cache.blocks).body,
    },
  })
  cache.revision = dto.revision
}

const scheduleNoteSave = (noteId) => {
  clearTimeout(noteSaveTimers.get(noteId))
  noteSaveTimers.set(
    noteId,
    setTimeout(() => {
      noteSaveTimers.delete(noteId)
      saveNoteBody(noteId).catch(() => {
        /* 自动保存失败时保留本地状态，等下一次编辑重试 */
      })
    }, 700),
  )
}

/** 立即提交还没到点的笔记保存（登出 / 页面隐藏 / 关闭时调用） */
const flushPendingNotes = () => {
  const ids = [...noteSaveTimers.keys()]
  for (const id of ids) {
    clearTimeout(noteSaveTimers.get(id))
    noteSaveTimers.delete(id)
  }
  return Promise.all(ids.map((id) => saveNoteBody(id).catch(() => null)))
}

if (typeof window !== 'undefined') {
  // 切到后台或离开页面时先回写，降低关闭页面丢最后一次编辑的概率
  window.addEventListener('pagehide', () => {
    flushPendingNotes()
  })
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'hidden') flushPendingNotes()
  })
}

export const updateNoteBlock = ({ id, content, checked } = {}) => {
  const noteId = blockOwners.get(id)
  const block = noteId ? noteCache.get(noteId)?.blocks.find((item) => item.id === id) : null
  if (!block) return Promise.resolve(null)
  if (content !== undefined) block.content = content
  if (checked !== undefined) block.checked = checked
  scheduleNoteSave(noteId)
  return Promise.resolve({ ...block })
}

let blockSeq = 0

export const addNoteBlock = ({ note_entry_id, block_type = 'text', content = '', after_id = null } = {}) => {
  const block = {
    id: `${note_entry_id}-block-local-${++blockSeq}`,
    note_entry_id,
    block_type,
    content,
    checked: block_type === 'todo' ? false : null,
    indent: 0,
    sort_order: 1,
  }
  const cache = noteCache.get(note_entry_id)
  if (cache) {
    block.sort_order = cache.blocks.length + 1
    const index = after_id ? cache.blocks.findIndex((item) => item.id === after_id) : -1
    if (index >= 0) cache.blocks.splice(index + 1, 0, block)
    else cache.blocks.push(block)
    blockOwners.set(block.id, note_entry_id)
    scheduleNoteSave(note_entry_id)
  }
  return Promise.resolve(block)
}

export const deleteNoteBlock = (id) => {
  const noteId = blockOwners.get(id)
  const cache = noteId ? noteCache.get(noteId) : null
  if (cache) {
    cache.blocks = cache.blocks.filter((item) => item.id !== id)
    blockOwners.delete(id)
    scheduleNoteSave(noteId)
  }
  return Promise.resolve({ id })
}

/** 侧栏概览与元信息 --------------------------------------------------- */

const sidebarLists = async () => {
  const range = monthRange()
  const [session, eventDtos, todoDtos, noteDtos] = await Promise.all([
    httpFetchSession(),
    fetchAllPages('/calendar/occurrences', { query: range }),
    fetchAllPages('/todos', { query: { includeCompleted: true } }),
    fetchAllPages('/notes'),
  ])
  return { session, eventDtos, todoDtos, noteDtos }
}

export const getSidebarSummary = async () => {
  const { session, eventDtos, todoDtos, noteDtos } = await sidebarLists()
  const events = eventDtos.map(normalizeEvent)
  const todoViews = todoDtos.map((dto) => todoToView(dto))
  const todayEvents = events.filter((event) => event.date === TODAY_KEY)
  const todayTodos = todoViews.filter((view) => view.todo_detail.due_at?.slice(0, 10) === TODAY_KEY)

  const at = (date, time) => (date && time ? `${date}T${time}:00+08:00` : '')
  return {
    user: sessionToUser(session),
    nav_counts: { calendar: eventDtos.length, todos: todoDtos.length, notes: noteDtos.length },
    briefing: {
      date_label: formatDateCN(TODAY_KEY),
      events: todayEvents.map((event) => ({
        id: event.id,
        title: event.title,
        start_at: at(event.date, event.allDay ? '00:00' : event.startTime),
        end_at: at(event.date, event.allDay ? '23:59' : event.endTime),
      })),
      todo_progress: {
        completed: todayTodos.filter((view) => view.entry.completion_status === 'completed').length,
        total: todayTodos.length,
      },
      todos: todayTodos.map((view) => ({
        id: view.entry.id,
        title: view.entry.title,
        completed: view.entry.completion_status === 'completed',
      })),
    },
  }
}

export const getWorkspaceMeta = async () => {
  const { session, eventDtos, todoDtos, noteDtos } = await sidebarLists()
  return {
    user: sessionToUser(session),
    nav_counts: { calendar: eventDtos.length, todos: todoDtos.length, notes: noteDtos.length },
    todo_lists: [ALL_LIST],
  }
}

/** AI 面板：后端为 /agent 与 /operations 异步流程，暂未接入，沿用本地演示数据 */
export const getAiTask = (id = 'ai-task-1') => {
  const task = ai_tasks.find((item) => item.id === id)
  if (!task) return Promise.reject(new Error('NOT_FOUND'))
  return Promise.resolve({
    task,
    steps: ai_task_steps.filter((step) => step.ai_task_id === id),
    changes: ai_task_changes
      .filter((change) => change.ai_task_id === id)
      .map((change) => ({ ...change, target_entry: null })),
  })
}

export const getAiAssistant = () =>
  Promise.resolve({ pending: ai_pending_tasks, queued: ai_queued_tasks, messages: ai_messages })
