/**
 * mock 取数实现：全部返回本地静态数据（模拟 Promise），不发真实请求。
 * 字段命名沿用 entries / calendar_event_details / todo_details / note_details，
 * 与后端契约保持同名。
 */
import {
  currentUser,
  entries,
  calendar_event_details,
  todo_details,
  note_details,
  buildOverview,
  ai_tasks,
  ai_task_steps,
  ai_task_changes,
  todo_lists,
  todo_list_items,
  note_blocks,
  ai_pending_tasks,
  ai_queued_tasks,
  ai_messages,
  countEntries,
} from '../mock/agendo'
import { TODAY_KEY, formatDateCN } from '@/utils/date'
import { buildDetails } from '../assemble'

/** mock 数据迁移：确保所有 entry 都有 related_refs / imported_dates / imported_to_todos 字段 */
for (const entry of entries) {
  if (entry.related_refs === undefined) entry.related_refs = []
  if (!Array.isArray(entry.imported_dates)) entry.imported_dates = []
  if (entry.imported_to_todos === undefined) entry.imported_to_todos = false
}

const delay = (payload, ms = 120) =>
  new Promise((resolve) => {
    setTimeout(() => resolve(structuredClone(payload)), ms)
  })

const findDetail = (list, key, value) => list.find((item) => item[key] === value)

const entryDateKey = (entry) => {
  if (entry.type === 'event') return findDetail(calendar_event_details, 'entry_id', entry.id)?.start_at?.slice(0, 10) ?? ''
  if (entry.type === 'todo') return findDetail(todo_details, 'entry_id', entry.id)?.due_at?.slice(0, 10) ?? ''
  return entry.created_at.slice(0, 10)
}

const decorate = (entry) => {
  const detail =
    entry.type === 'event'
      ? findDetail(calendar_event_details, 'entry_id', entry.id)
      : entry.type === 'todo'
        ? findDetail(todo_details, 'entry_id', entry.id)
        : findDetail(note_details, 'entry_id', entry.id)

  return { ...entry, detail: detail || null }
}

const NOW = new Date().toISOString()

/** mock 模式下用本地标记模拟「Cookie 会话仍然有效」，刷新后仍能恢复登录态 */
const MOCK_AUTH_KEY = 'agendo-mock-auth'

const mockSession = () => ({
  user: currentUser,
  csrfToken: 'mock-csrf-token',
  expiresAt: new Date(Date.now() + 8 * 60 * 60 * 1000).toISOString(),
})

const readMockAuth = () => {
  try {
    return localStorage.getItem(MOCK_AUTH_KEY) === '1'
  } catch {
    return false
  }
}

const writeMockAuth = (authorized) => {
  try {
    if (authorized) localStorage.setItem(MOCK_AUTH_KEY, '1')
    else localStorage.removeItem(MOCK_AUTH_KEY)
  } catch {
    /* 隐私模式下写入失败时忽略 */
  }
}

/** POST /session：登录，返回 { user, csrfToken, expiresAt } */
export const login = async ({ username, password } = {}) => {
  if (!username || !password) throw new Error('请输入登录名和密码')
  await delay(null, 300)
  writeMockAuth(true)
  return mockSession()
}

/** GET /session：恢复会话（刷新页面时调用） */
export const fetchSession = async () => {
  if (!readMockAuth()) throw new Error('未登录')
  return mockSession()
}

/** DELETE /session：登出 */
export const logout = async () => {
  writeMockAuth(false)
  return null
}

/** GET /calendar?from=&to=&type=&include_completed= */
export const getCalendar = ({ from, to, type = null, include_completed = false } = {}) => {
  const inRange = entries.filter((entry) => {
    if (entry.deleted_at) return false
    // 日程按 start_at 落在区间内；待办 / 备忘只有被「导入到日程」的日期才计入日历视图
    if (entry.type === 'event') {
      const dateKey = entryDateKey(entry)
      if (from && dateKey < from) return false
      if (to && dateKey > to) return false
    } else {
      const dates = entry.imported_dates || []
      if (from || to) {
        const hit = dates.some((d) => (!from || d >= from) && (!to || d <= to))
        if (!hit) return false
      }
    }
    if (type && entry.type !== type) return false
    if (!include_completed && entry.type === 'todo' && entry.completion_status === 'completed') {
      return false
    }
    return true
  })

  const ids = new Set(inRange.map((entry) => entry.id))
  const lists = {
    entries: inRange,
    calendar_event_details: calendar_event_details.filter((detail) => ids.has(detail.entry_id)),
    todo_details: todo_details.filter((detail) => ids.has(detail.entry_id)),
    note_details: note_details.filter((detail) => ids.has(detail.entry_id)),
  }

  return delay({
    ...lists,
    details: buildDetails(lists),
    overview: buildOverview({ from, to }),
    nav_counts: countEntries(),
  })
}

/** GET /calendar/events/{id} 等详情接口的统一模拟 */
export const getEntry = (id) => {
  const entry = entries.find((item) => item.id === id)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  return delay({ ...decorate(entry), related_refs: entry.related_refs || [], linked_notes: [] })
}

/** 查询与某个条目相关的日程 / 待办（笔记页「相关日程 / 相关待办」使用） */
export const getRelatedEntries = (id) => {
  const target = entries.find((item) => item.id === id)
  if (!target) return Promise.reject(new Error('NOT_FOUND'))
  const ids = new Set((target.related_refs || []).map((ref) => ref.id))
  for (const entry of entries) {
    if (entry.deleted_at || entry.id === id) continue
    if ((entry.related_refs || []).some((ref) => ref.id === id)) ids.add(entry.id)
  }
  const related = entries
    .filter((entry) => ids.has(entry.id) && !entry.deleted_at && (entry.type === 'todo' || entry.type === 'event'))
    .map(decorate)
  return delay(related, 80)
}

/**
 * PATCH /todos/{id}、PATCH /calendar/events/{id}、PATCH /notes/{id} 的统一模拟。
 * detail 里带的是抽屉编辑后的时间 / 优先级等字段，需要一并写回。
 */
export const updateEntry = (id, patch = {}) => {
  const entry = entries.find((item) => item.id === id)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  const { title, description, completion_status, priority, detail, related_refs } = patch
  if (title !== undefined) entry.title = title
  if (description !== undefined) {
    entry.description = description
    if (entry.type === 'note') {
      const note = findDetail(note_details, 'entry_id', id)
      if (note) note.content_text = description
    }
  }
  if (completion_status !== undefined) {
    entry.completion_status = completion_status
    const todo = findDetail(todo_details, 'entry_id', id)
    if (todo) todo.completed_at = completion_status === 'completed' ? NOW : null
  }
  if (priority !== undefined) {
    const todo = findDetail(todo_details, 'entry_id', id)
    if (todo) todo.priority = priority
  }
  if (detail) {
    if (entry.type === 'event') {
      const target = findDetail(calendar_event_details, 'entry_id', id)
      if (target) {
        if (detail.start_at !== undefined) target.start_at = detail.start_at
        if (detail.end_at !== undefined) target.end_at = detail.end_at
        if (detail.is_all_day !== undefined) target.is_all_day = detail.is_all_day
        if (detail.recurrence_rule !== undefined) target.recurrence_rule = detail.recurrence_rule
        if (detail.reminder_minutes !== undefined) target.reminder_minutes = detail.reminder_minutes
      }
    } else if (entry.type === 'todo') {
      const target = findDetail(todo_details, 'entry_id', id)
      if (target) {
        if (detail.due_at !== undefined) target.due_at = detail.due_at
        if (detail.priority !== undefined) target.priority = detail.priority
      }
    }
  }
  if (related_refs !== undefined) {
    entry.related_refs = (related_refs || []).map((ref) => ({ type: ref.type, id: ref.id }))
  }
  entry.updated_at = NOW
  entry.version = (entry.version || 1) + 1
  return delay(decorate(entry), 140)
}

/** PUT /entries/{id}/related-refs —— 覆盖式更新手动关联条目 */
export const setEntryRelatedRefs = (id, refs = []) => {
  const entry = entries.find((item) => item.id === id)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  entry.related_refs = refs.map((r) => ({ type: r.type, id: r.id }))
  return delay(decorate(entry), 80)
}

/** 把待办 / 备忘导入到日程的指定日期（一条可导入到多个日期） */
export const importToCalendar = (id, dateKey) => {
  const entry = entries.find((item) => item.id === id)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  if (!Array.isArray(entry.imported_dates)) entry.imported_dates = []
  if (!entry.imported_dates.includes(dateKey)) {
    entry.imported_dates.push(dateKey)
    entry.imported_dates.sort()
  }
  entry.updated_at = NOW
  return delay(decorate(entry), 80)
}

/** 从日程移除某个导入日期 */
export const removeFromCalendar = (id, dateKey) => {
  const entry = entries.find((item) => item.id === id)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  if (Array.isArray(entry.imported_dates)) {
    entry.imported_dates = entry.imported_dates.filter((d) => d !== dateKey)
  }
  entry.updated_at = NOW
  return delay(decorate(entry), 80)
}

/** 把备忘导入到待办中心（仅切换显隐，不改条目类型） */
export const importToTodos = (id) => {
  const entry = entries.find((item) => item.id === id)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  entry.imported_to_todos = true
  entry.updated_at = NOW
  return delay(decorate(entry), 80)
}

/** 从待办中心移除导入的备忘 */
export const removeFromTodos = (id) => {
  const entry = entries.find((item) => item.id === id)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  entry.imported_to_todos = false
  entry.updated_at = NOW
  return delay(decorate(entry), 80)
}

let entrySeq = 0

/** POST /todos、POST /calendar/events、POST /notes 的统一模拟 */
export const createEntry = ({
  type = 'event',
  title,
  description = '',
  detail = {},
  related_refs = [],
} = {}) => {
  const id = `entry-new-${++entrySeq}`
  const entry = {
    id,
    user_id: currentUser.id,
    type,
    title: title || (type === 'event' ? '未命名日程' : type === 'todo' ? '未命名待办' : '未命名笔记'),
    description,
    completion_status: type === 'todo' ? 'pending' : null,
    deleted_at: null,
    created_via: 'manual',
    version: 1,
    created_at: NOW,
    updated_at: NOW,
    related_refs: related_refs.map((ref) => ({ type: ref.type, id: ref.id })),
    imported_dates: [],
    imported_to_todos: false,
  }
  entries.push(entry)

  if (type === 'event') {
    calendar_event_details.push({
      entry_id: id,
      start_at: detail.start_at || `${TODAY_KEY}T09:00:00+08:00`,
      end_at: detail.end_at || `${TODAY_KEY}T10:00:00+08:00`,
      is_all_day: false,
      timezone: 'Asia/Shanghai',
      recurrence_rule: null,
      series_id: null,
      reminder_minutes: 15,
    })
  } else if (type === 'todo') {
    todo_details.push({
      entry_id: id,
      due_at: detail.due_at || `${TODAY_KEY}T18:00:00+08:00`,
      completed_at: null,
      priority: detail.priority || 'normal',
    })
    todo_list_items.push({ todo_list_id: detail.list_id || 'list-work', entry_id: id, sort_order: 999 })
  } else {
    note_details.push({
      entry_id: id,
      content_json: { type: 'doc', text: description },
      content_text: description,
    })
    note_blocks.push({
      id: `${id}-block-1`,
      note_entry_id: id,
      block_type: 'heading',
      content: entry.title,
      checked: null,
      indent: 0,
      sort_order: 1,
    })
  }
  return delay(decorate(entry), 200)
}

/** DELETE /todos/{id}、DELETE /calendar/events/{id}、DELETE /notes/{id}（软删除） */
export const deleteEntry = (id) => {
  const entry = entries.find((item) => item.id === id)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  entry.deleted_at = NOW
  return delay({ id, deleted_at: NOW }, 120)
}

/** GET /ai/tasks/{id} */
export const getAiTask = (id = 'ai-task-1') => {
  const task = ai_tasks.find((item) => item.id === id)
  if (!task) return Promise.reject(new Error('NOT_FOUND'))
  return delay({
    task,
    steps: ai_task_steps.filter((step) => step.ai_task_id === id),
    changes: ai_task_changes
      .filter((change) => change.ai_task_id === id)
      .map((change) => ({
        ...change,
        target_entry: entries.find((entry) => entry.id === change.target_entry_id) || null,
      })),
  })
}

/** AI 浮窗内容 */
export const getAiAssistant = () =>
  delay({ pending: ai_pending_tasks, queued: ai_queued_tasks, messages: ai_messages }, 60)

export const getSidebarSummary = () => {
  const todayEvents = entries
    .filter((entry) => entry.type === 'event' && !entry.deleted_at && entryDateKey(entry) === TODAY_KEY)
    .sort((a, b) => {
      const aDetail = findDetail(calendar_event_details, 'entry_id', a.id)
      const bDetail = findDetail(calendar_event_details, 'entry_id', b.id)
      return (aDetail?.start_at || '').localeCompare(bDetail?.start_at || '')
    })
  // 今日日程里的待办：导入到今天的待办 + 日程条目关联的待办（去重）
  const relatedTodoIds = new Set(
    todayEvents.flatMap((entry) =>
      (entry.related_refs || []).filter((ref) => ref.type === 'todo').map((ref) => ref.id),
    ),
  )
  const scheduleTodos = entries
    .filter((entry) => {
      if (entry.type !== 'todo' || entry.deleted_at) return false
      return (entry.imported_dates || []).includes(TODAY_KEY) || relatedTodoIds.has(entry.id)
    })
    .sort((a, b) => {
      const aDetail = findDetail(todo_details, 'entry_id', a.id)
      const bDetail = findDetail(todo_details, 'entry_id', b.id)
      return (aDetail?.due_at || '').localeCompare(bDetail?.due_at || '')
    })

  return delay({
    user: currentUser,
    nav_counts: countEntries(),
    briefing: {
      date_label: formatDateCN(TODAY_KEY),
      events: todayEvents.map((entry) => {
        const detail = findDetail(calendar_event_details, 'entry_id', entry.id)
        return {
          id: entry.id,
          title: entry.title,
          start_at: detail?.start_at || '',
          end_at: detail?.end_at || '',
        }
      }),
      todo_progress: {
        completed: scheduleTodos.filter((entry) => entry.completion_status === 'completed').length,
        total: scheduleTodos.length,
      },
      todos: scheduleTodos.map((entry) => ({
        id: entry.id,
        title: entry.title,
        completed: entry.completion_status === 'completed',
      })),
    },
  })
}

/** 工作空间元信息：计数、待办清单 */
export const getWorkspaceMeta = () =>
  delay({
    user: currentUser,
    nav_counts: countEntries(),
    todo_lists,
  })

/** GET /todos?list_id= */
export const getTodos = ({ list_id = null, include_completed = true } = {}) => {
  const visible = entries.filter((entry) => {
    if (entry.deleted_at || entry.type !== 'todo') return false
    if (!include_completed && entry.completion_status === 'completed') return false
    if (list_id && !todo_list_items.some((item) => item.todo_list_id === list_id && item.entry_id === entry.id)) {
      return false
    }
    return true
  })
  const ids = new Set(visible.map((entry) => entry.id))
  return delay({
    entries: visible,
    todo_details: todo_details.filter((detail) => ids.has(detail.entry_id)),
    todo_lists,
    todo_list_items: todo_list_items.filter((item) => ids.has(item.entry_id)),
  })
}

/** POST /todos/{id}/state */
export const toggleTodo = (entryId, completed) => {
  const entry = entries.find((item) => item.id === entryId)
  if (!entry) return Promise.reject(new Error('NOT_FOUND'))
  entry.completion_status = completed ? 'completed' : 'pending'
  entry.updated_at = NOW
  entry.version = (entry.version || 1) + 1
  const detail = findDetail(todo_details, 'entry_id', entryId)
  if (detail) detail.completed_at = completed ? NOW : null
  return delay({ entry: structuredClone(entry) }, 80)
}

/** POST /todos —— 把笔记任务块或 AI 结果写入某个清单 */
let importSeq = 0
export const importTasksToList = ({ note_id = null, list_id = 'list-work', tasks = [] } = {}) => {
  const created = tasks.map((task, index) => {
    const id = `entry-import-${++importSeq}`
    entries.push({
      id,
      user_id: currentUser.id,
      type: 'todo',
      title: task.content,
      description: note_id ? '从备忘笔记导入' : '来自 AI 助手',
      completion_status: task.checked ? 'completed' : 'pending',
      deleted_at: null,
      created_via: note_id ? 'note_import' : 'ai',
      version: 1,
      created_at: NOW,
      updated_at: NOW,
      // 从笔记任务块导入时，反向记录来源笔记，笔记页据此展示「相关待办」
      related_refs: note_id ? [{ type: 'note', id: note_id }] : [],
      imported_dates: [],
      imported_to_todos: false,
    })
    todo_details.push({ entry_id: id, due_at: NOW, completed_at: task.checked ? NOW : null, priority: 'normal' })
    todo_list_items.push({ todo_list_id: list_id, entry_id: id, sort_order: 1000 + index })
    return { id, title: task.content }
  })
  return delay({ created }, 260)
}

/** GET /notes */
export const getNotes = () => {
  const notes = entries.filter((entry) => entry.type === 'note' && !entry.deleted_at).map(decorate)
  return delay({ entries: notes, note_blocks })
}

let blockSeq = 0

/** PATCH /notes/blocks/{id} */
export const updateNoteBlock = ({ id, content, checked } = {}) => {
  const block = note_blocks.find((item) => item.id === id)
  if (block) {
    if (content !== undefined) block.content = content
    if (checked !== undefined) block.checked = checked
  }
  return delay(block || null, 40)
}

/** POST /notes/blocks */
export const addNoteBlock = ({ note_entry_id, block_type = 'text', content = '', after_id = null } = {}) => {
  const siblings = note_blocks.filter((block) => block.note_entry_id === note_entry_id)
  const block = {
    id: `${note_entry_id}-block-new-${++blockSeq}`,
    note_entry_id,
    block_type,
    content,
    checked: block_type === 'todo' ? false : null,
    indent: 0,
    sort_order: siblings.length + 1,
  }
  if (after_id) {
    const index = note_blocks.findIndex((item) => item.id === after_id)
    if (index >= 0) note_blocks.splice(index + 1, 0, block)
    else note_blocks.push(block)
  } else {
    note_blocks.push(block)
  }
  return delay(block, 80)
}

/** DELETE /notes/blocks/{id} */
export const deleteNoteBlock = (id) => {
  const index = note_blocks.findIndex((item) => item.id === id)
  if (index >= 0) note_blocks.splice(index, 1)
  return delay({ id }, 60)
}
