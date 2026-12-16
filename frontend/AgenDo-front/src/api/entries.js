import { addDays, parseDateKey, toDateKey, TODAY_KEY } from '@/utils/date'
import { readPages, request } from './http'

export const DEFAULT_LIST = { id: 'list-work', name: '全部待办', sort_order: 0 }
const basePaths = { todo: '/todos', event: '/calendar/events', note: '/notes' }
const priorities = { later: 'DEFERABLE', normal: 'NORMAL', important: 'IMPORTANT', urgent: 'URGENT' }
const businessTime = (date, time) => time ? `${date}T${time.length === 5 ? time + ':00' : time}+08:00` : date

export function entryPath(id) {
  const [type, key, occurrence] = String(id).split(':')
  if (type === 'series') return `/calendar/series/${encodeURIComponent(key)}/occurrences/${encodeURIComponent(occurrence)}`
  if (!basePaths[type] || !key) throw new Error('请先保存条目')
  return `${basePaths[type]}/${encodeURIComponent(key)}`
}

// The existing drawer and preview render rich text. The HTTP field is plain text.
function displayDescription(text = '') {
  return text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('\n', '<br>')
}

function descriptionText(html) {
  if (!html) return null
  const parsed = new DOMParser().parseFromString(html.replace(/<br\s*\/?>|<\/(?:div|p)>/gi, '\n'), 'text/html')
  return parsed.body.textContent.trim() || null
}

export function displayEntry(type, resource) {
  const id = resource.seriesId
    ? `series:${resource.seriesId}:${resource.occurrenceNo}`
    : `${type}:${resource.id}`
  const entry = {
    id, type, title: resource.title, revision: resource.revision,
    description: displayDescription(resource.description ?? ''),
    related_refs: [], tags: [],
    created_at: resource.createdAt ?? '', updated_at: resource.updatedAt ?? '',
    completion_status: type === 'todo'
      ? { OPEN: 'pending', COMPLETED: 'completed', CANCELED: 'canceled' }[resource.status]
      : null,
  }
  const detail = { entry_id: id }
  if (type === 'todo') {
    Object.assign(detail, {
      deadline: resource.deadline,
      due_at: resource.deadline ? businessTime(resource.deadline.date, resource.deadline.time) : null,
      priority: Object.keys(priorities).find((key) => priorities[key] === resource.priority) ?? 'normal',
      display_status: resource.displayStatus,
      reminder: resource.reminder,
      effectiveReminderMode: resource.effectiveReminderMode,
    })
  }
  if (type === 'event') {
    Object.assign(detail, {
      start_at: businessTime(resource.date, resource.startTime ?? '00:00'),
      end_at: businessTime(resource.date, resource.endTime ?? '23:59'),
      is_all_day: resource.allDay,
      recurrence: resource.recurrence,
      recurrence_rule: resource.recurrence?.type.toLowerCase() ?? null,
      reminder: resource.reminder,
      reminder_minutes: resource.reminder?.type === 'BEFORE_MINUTES' ? resource.reminder.value : 0,
    })
  }
  return { ...entry, detail }
}

const typeOf = (id) => id.startsWith('series:') ? 'event' : id.split(':')[0]

export async function readEntry(id) {
  return displayEntry(typeOf(id), await request(entryPath(id)))
}

function deadline(value) {
  if (!value) return null
  const [date, time] = value.split('T')
  return time ? { type: 'DATETIME', date, time: time.slice(0, 5) } : { type: 'DATE', date }
}

function eventFields(detail) {
  if (!detail?.start_at) return {}
  const date = detail.start_at.slice(0, 10)
  const type = detail.recurrence_rule?.toUpperCase()
  const allDay = Boolean(detail.is_all_day)
  const minutes = detail.reminder_minutes
  const reminder = detail.reminder ?? (minutes && !allDay ? { type: 'BEFORE_MINUTES', value: minutes } : { type: 'NONE' })
  return {
    date, allDay, reminder,
    startTime: allDay ? null : detail.start_at.slice(11, 16),
    endTime: allDay ? null : detail.end_at.slice(11, 16),
    recurrence: detail.recurrence !== undefined ? detail.recurrence : type === 'MONTHLY' ? { type, dayOfMonth: Number(date.slice(-2)) } : type ? { type } : null,
  }
}

export async function createEntry({ type = 'event', title, description = '', detail = {}, links, key } = {}) {
  const body = { title: title || { event: '未命名日程', todo: '未命名待办', note: '未命名笔记' }[type] }
  if (type === 'event') {
    Object.assign(body, eventFields(detail), { description: descriptionText(description) })
  } else if (type === 'todo') {
    Object.assign(body, {
      description: descriptionText(description), priority: priorities[detail.priority ?? 'normal'], deadline: deadline(detail.due_at), reminder: detail.reminder,
    })
  } else {
    const text = descriptionText(description)
    body.body = text ? [{ type: 'PARAGRAPH', runs: [{ text }] }] : []
  }
  if (links?.length) body.links = links
  const requestKey = key ?? (type === 'event' && body.recurrence ? crypto.randomUUID() : undefined)
  const headers = requestKey ? { 'Idempotency-Key': requestKey } : undefined
  return displayEntry(type, await request(basePaths[type], { method: 'POST', body, headers }))
}

export async function updateEntry(id, { title, description, priority, completion_status, detail, revision, scope } = {}) {
  const path = entryPath(id)
  const type = typeOf(id)
  const original = await readEntry(id)
  let currentRevision = revision ?? original.revision
  const changes = { title }
  if (description !== undefined && type !== 'note') changes.description = descriptionText(description)
  if (type === 'todo') {
    if (priority !== undefined) changes.priority = priorities[priority]
    if (detail && detail.due_at !== original.detail.due_at) changes.deadline = deadline(detail.due_at)
    if (detail?.reminder && JSON.stringify(detail.reminder) !== JSON.stringify(original.detail.reminder)) changes.reminder = detail.reminder
  }
  if (type === 'event' && detail) {
    const fields = eventFields(detail)
    const previous = eventFields(original.detail)
    for (const [key, value] of Object.entries(fields)) {
      if (JSON.stringify(value) !== JSON.stringify(previous[key])) changes[key] = value
    }
  }
  if (Object.values(changes).some((value) => value !== undefined)) {
    let body = { revision: currentRevision, ...changes }
    if (id.startsWith('series:')) {
      if (!scope) throw new Error('请选择重复日程的修改范围')
      if (changes.recurrence === null) throw new Error('当前页面无法将重复日程改为不重复')
      body = { revision: currentRevision, scope, changes }
    }
    const result = await request(path, { method: 'PATCH', body })
    currentRevision = result.revision
  }
  if (type === 'todo' && completion_status && completion_status !== original.completion_status) {
    await toggleTodo(id, completion_status === 'completed', currentRevision)
  }
  return id.startsWith('series:') ? null : readEntry(id)
}

export async function toggleTodo(id, completed, revision) {
  return changeTodoState(id, completed ? 'COMPLETE' : 'REOPEN', revision)
}

export async function changeTodoState(id, action, revision) {
  const path = entryPath(id)
  const currentRevision = revision ?? (await readEntry(id)).revision
  const resource = await request(path + '/state', {
    method: 'POST', body: { revision: currentRevision, action },
  })
  return { entry: displayEntry('todo', resource) }
}

export async function deleteEntry(id, revision, scope) {
  return request(entryPath(id), {
    method: 'DELETE',
    query: { revision: revision ?? (await readEntry(id)).revision, scope },
  })
}

export function checkEventConflicts(id, detail) {
  const { date, allDay, startTime, endTime } = eventFields(detail)
  const [type, key, occurrenceNo] = id.split(':')
  const exclude = type === 'series' ? { seriesId: key, occurrenceNo } : type === 'event' ? { id: key } : undefined
  return request('/calendar/conflicts', { method: 'POST', body: { date, allDay, startTime, endTime, exclude } })
}

export async function getTodos({ list_id, include_completed = true } = {}) {
  // 后端默认不返回已完成待办，必须显式声明，否则完成项会从统计和列表中消失
  const resources = await readPages('/todos', { includeCompleted: true })
  const entries = resources.map((resource) => displayEntry('todo', resource)).filter((entry) =>
    (!list_id || list_id === DEFAULT_LIST.id) && (include_completed || entry.completion_status !== 'completed'),
  )
  return {
    entries, tags: [], entry_tags: [],
    todo_details: entries.map((entry) => entry.detail), todo_lists: [DEFAULT_LIST],
    todo_list_items: entries.map((entry, sort_order) => ({ todo_list_id: DEFAULT_LIST.id, entry_id: entry.id, sort_order })),
  }
}

export async function getCalendar({ from = TODAY_KEY, to = from, type, include_completed = false } = {}) {
  const [events, { entries: allTodos }] = await Promise.all([
    readPages('/calendar/occurrences', { from, to: toDateKey(addDays(parseDateKey(to), 1)) }),
    getTodos(),
  ])
  const todos = allTodos.filter((entry) => {
    const date = entry.detail.deadline?.date
    return date >= from && date <= to
  })
  const entries = [...events.map((event) => displayEntry('event', event)), ...todos].filter((entry) =>
    (!type || entry.type === type) && (include_completed || entry.completion_status !== 'completed'),
  )
  return {
    entries, tags: [], entry_tags: [], note_details: [],
    calendar_event_details: entries.filter((entry) => entry.type === 'event').map((entry) => entry.detail),
    todo_details: entries.filter((entry) => entry.type === 'todo').map((entry) => entry.detail),
    overview: {
      range_label: '日历概览', event_count: events.length, todo_count: todos.length, note_count: 0,
      todo_completed: todos.filter((entry) => entry.completion_status === 'completed').length,
    },
    nav_counts: { calendar: events.length, todos: allTodos.length, notes: 0 },
  }
}
