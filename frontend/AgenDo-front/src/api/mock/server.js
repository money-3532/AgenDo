import {
  currentUser,
  entries as seedEntries,
  calendar_event_details as seedEventDetails,
  todo_details as seedTodoDetails,
  note_blocks as seedNoteBlocks,
} from './agendo'
import { addDays, daysBetween, parseDateKey, TODAY_KEY, toDateKey } from '@/utils/date'

const AUTH_KEY = 'agendo-mock-auth'
const priorities = { later: 'DEFERABLE', normal: 'NORMAL', important: 'IMPORTANT', urgent: 'URGENT' }
const todoStatuses = { pending: 'OPEN', completed: 'COMPLETED', canceled: 'CANCELED' }
let sequence = 0

const nextId = (prefix) => `${prefix}-local-${++sequence}`
const now = () => new Date().toISOString()
const copy = (value) => structuredClone(value)
const respond = (value) => new Promise((resolve) => setTimeout(() => resolve(copy(value)), 40))
const page = (items) => ({ items, nextCursor: null })
const decode = (value) => decodeURIComponent(value)

function fail(message, status = 400, code = 'VALIDATION_FAILED') {
  throw Object.assign(new Error(message), { status, code })
}

function find(resources, id) {
  const resource = resources.find((item) => item.id === id)
  if (!resource) fail('条目不存在或已删除', 404, 'NOT_FOUND')
  return resource
}

function touch(resource) {
  resource.revision = String(Number(resource.revision || 0) + 1)
  resource.updatedAt = now()
  return resource
}

function remove(resources, id) {
  const index = resources.findIndex((item) => item.id === id)
  if (index < 0) fail('条目不存在或已删除', 404, 'NOT_FOUND')
  resources.splice(index, 1)
}

function deadline(value) {
  if (!value) return null
  const [date, time] = value.split('T')
  return time ? { type: 'DATETIME', date, time: time.slice(0, 5) } : { type: 'DATE', date }
}

const todos = seedEntries.filter((entry) => entry.type === 'todo' && !entry.deleted_at).map((entry) => {
  const detail = seedTodoDetails.find((item) => item.entry_id === entry.id)
  return {
    id: entry.id,
    title: entry.title,
    revision: String(entry.version || 1),
    description: entry.description || '',
    createdAt: entry.created_at,
    updatedAt: entry.updated_at,
    status: todoStatuses[entry.completion_status] || 'OPEN',
    deadline: deadline(detail?.due_at),
    priority: priorities[detail?.priority] || 'NORMAL',
    reminder: { mode: 'ENABLED' },
  }
})

const events = seedEntries.filter((entry) => entry.type === 'event' && !entry.deleted_at).map((entry) => {
  const detail = seedEventDetails.find((item) => item.entry_id === entry.id)
  return {
    id: entry.id,
    title: entry.title,
    revision: String(entry.version || 1),
    description: entry.description || '',
    createdAt: entry.created_at,
    updatedAt: entry.updated_at,
    date: detail?.start_at.slice(0, 10) || TODAY_KEY,
    startTime: detail?.is_all_day ? null : detail?.start_at.slice(11, 16) || '09:00',
    endTime: detail?.is_all_day ? null : detail?.end_at.slice(11, 16) || '10:00',
    allDay: Boolean(detail?.is_all_day),
    recurrence: null,
    reminder: detail?.reminder_minutes ? { type: 'BEFORE_MINUTES', value: detail.reminder_minutes } : { type: 'NONE' },
  }
})

function noteBody(noteId) {
  return seedNoteBlocks.filter((block) => block.note_entry_id === noteId)
    .sort((left, right) => left.sort_order - right.sort_order)
    .map((block) => {
      const runs = block.content ? [{ text: block.content }] : []
      if (block.block_type === 'todo') return { type: 'CHECKLIST', items: [{ checked: Boolean(block.checked), runs }] }
      if (block.block_type === 'bullet') return { type: 'LIST', ordered: false, items: [{ runs }] }
      return { type: 'PARAGRAPH', runs }
    })
}

const notes = seedEntries.filter((entry) => entry.type === 'note' && !entry.deleted_at).map((entry) => ({
  id: entry.id,
  title: entry.title,
  revision: String(entry.version || 1),
  description: entry.description || '',
  createdAt: entry.created_at,
  updatedAt: entry.updated_at,
  body: noteBody(entry.id),
}))

const relations = []

function todoView(todo) {
  const displayStatus = todo.status !== 'OPEN' ? todo.status : todo.deadline?.date < TODAY_KEY ? 'OVERDUE' : 'OPEN'
  return { ...todo, displayStatus }
}

function readAuth() {
  try { return localStorage.getItem(AUTH_KEY) === '1' } catch { return false }
}

function writeAuth(authenticated) {
  try {
    if (authenticated) localStorage.setItem(AUTH_KEY, '1')
    else localStorage.removeItem(AUTH_KEY)
  } catch { /* 隐私模式下仅保留当前页面内的mock会话 */ }
}

function session() {
  return {
    user: { id: currentUser.id, username: currentUser.name },
    csrfToken: 'mock-csrf-token',
    expiresAt: new Date(Date.now() + 8 * 3600000).toISOString(),
  }
}

function createRelations(left, links = []) {
  for (const right of links) {
    if (relations.some((item) => JSON.stringify(item.left) === JSON.stringify(left) && JSON.stringify(item.right) === JSON.stringify(right))) continue
    relations.push({ id: nextId('relation'), left: copy(left), right: copy(right) })
  }
}

function dropRelations(ref) {
  const matches = (endpoint) => endpoint.type === ref.type && endpoint.id === ref.id
  for (let index = relations.length - 1; index >= 0; index -= 1) {
    if (matches(relations[index].left) || matches(relations[index].right)) relations.splice(index, 1)
  }
}

function occurrenceOn(event, date, occurrenceNo) {
  return { ...event, seriesId: event.id, occurrenceNo: String(occurrenceNo), date }
}

function occurrences(from, to) {
  const result = []
  for (const event of events) {
    if (!event.recurrence) {
      if ((!from || event.date >= from) && (!to || event.date < to)) result.push(event)
      continue
    }
    const start = !from || from < event.date ? event.date : from
    for (let date = start; !to || date < to; date = toDateKey(addDays(parseDateKey(date), 1))) {
      const offset = daysBetween(event.date, date)
      const weekday = (parseDateKey(date).getDay() + 6) % 7 + 1
      const matches = event.recurrence.type === 'DAILY'
        || event.recurrence.type === 'WEEKLY' && (event.recurrence.weekdays || [weekday]).includes(weekday)
        || event.recurrence.type === 'MONTHLY' && Number(date.slice(-2)) === event.recurrence.dayOfMonth
      if (matches) result.push(occurrenceOn(event, date, daysBetween(event.date, date)))
      if (offset > 370) break
    }
  }
  return result
}

function seriesOccurrence(id, occurrenceNo) {
  const event = find(events, id)
  const date = toDateKey(addDays(parseDateKey(event.date), Number(occurrenceNo)))
  return occurrenceOn(event, date, occurrenceNo)
}

function noteText(note) {
  return note.body.flatMap((node) => node.runs ? [node.runs.map((run) => run.text).join('')]
    : (node.items || []).map((item) => item.runs.map((run) => run.text).join(''))).join('\n')
}

function search(query) {
  const q = (query.q || '').toLowerCase()
  const result = []
  if (!query.type || query.type === 'TODO') {
    for (const todo of todos) {
      const view = todoView(todo)
      const date = todo.deadline?.date
      if (q && !`${todo.title}\n${todo.description}`.toLowerCase().includes(q)) continue
      if (query.status && query.status !== view.displayStatus) continue
      if (query.from && (!date || date < query.from) || query.to && (!date || date >= query.to)) continue
      result.push({ ref: { type: 'TODO', id: todo.id }, title: todo.title, summary: todo.description })
    }
  }
  for (const event of occurrences(query.from, query.to)) {
    const type = event.seriesId ? 'CALENDAR_SERIES' : 'CALENDAR_EVENT'
    if (query.type && query.type !== type || q && !`${event.title}\n${event.description}`.toLowerCase().includes(q)) continue
    result.push({ ref: { type, id: event.seriesId || event.id }, occurrenceNo: event.occurrenceNo, title: event.title, summary: event.description })
  }
  if (!query.type || query.type === 'NOTE') {
    for (const note of notes) {
      if (q && !`${note.title}\n${noteText(note)}`.toLowerCase().includes(q)) continue
      result.push({ ref: { type: 'NOTE', id: note.id }, title: note.title, summary: note.description })
    }
  }
  return result
}

export async function mockRequest(path, { method = 'GET', body, query = {}, login = false } = {}) {
  if (path === '/session') {
    if (method === 'GET') {
      if (!readAuth()) fail('未登录', 401, 'AUTH_REQUIRED')
      return respond(session())
    }
    if (method === 'POST') {
      if (!(body?.username || body?.email || body?.phone) || !body?.password) fail('请输入登录名和密码')
      writeAuth(true)
      return respond(session())
    }
    if (method === 'DELETE') {
      writeAuth(false)
      return respond(null)
    }
  }

  if (path === '/account-capabilities' && method === 'GET') {
    return respond({ registration: false, email: false, phone: false })
  }
  if (!login && !readAuth()) fail('未登录', 401, 'AUTH_REQUIRED')

  if (path === '/todos') {
    if (method === 'GET') return respond(page(todos.map(todoView)))
    if (method === 'POST') {
      const timestamp = now()
      const todo = {
        id: nextId('todo'), title: body.title, revision: '1', description: body.description || '',
        createdAt: timestamp, updatedAt: timestamp, status: 'OPEN', deadline: body.deadline || null,
        priority: body.priority || 'NORMAL', reminder: body.reminder || { mode: 'ENABLED' },
      }
      todos.push(todo)
      return respond(todoView(todo))
    }
  }

  const todoMatch = path.match(/^\/todos\/([^/]+)(\/state)?$/)
  if (todoMatch) {
    const id = decode(todoMatch[1])
    const todo = find(todos, id)
    if (todoMatch[2] && method === 'POST') {
      const statuses = { COMPLETE: 'COMPLETED', REOPEN: 'OPEN', CANCEL: 'CANCELED' }
      if (!statuses[body.action]) fail('不支持的待办状态操作')
      todo.status = statuses[body.action]
      return respond(todoView(touch(todo)))
    }
    if (method === 'GET') return respond(todoView(todo))
    if (method === 'PATCH') {
      for (const key of ['title', 'description', 'deadline', 'priority', 'reminder']) {
        if (Object.hasOwn(body, key)) todo[key] = body[key]
      }
      return respond(todoView(touch(todo)))
    }
    if (method === 'DELETE') {
      remove(todos, id)
      dropRelations({ type: 'TODO', id })
      return respond(null)
    }
  }

  if (path === '/calendar/occurrences' && method === 'GET') return respond(page(occurrences(query.from, query.to)))
  if (path === '/calendar/conflicts' && method === 'POST') return respond({ conflicts: [] })
  if (path === '/calendar/events' && method === 'POST') {
    const timestamp = now()
    const event = {
      id: nextId('event'), title: body.title, revision: '1', description: body.description || '',
      createdAt: timestamp, updatedAt: timestamp, date: body.date || TODAY_KEY,
      startTime: body.allDay ? null : body.startTime || '09:00', endTime: body.allDay ? null : body.endTime || '10:00',
      allDay: Boolean(body.allDay), recurrence: body.recurrence || null, reminder: body.reminder || { type: 'NONE' },
    }
    events.push(event)
    createRelations({ type: 'CALENDAR_EVENT', id: event.id }, body.links)
    return respond(event)
  }

  const seriesMatch = path.match(/^\/calendar\/series\/([^/]+)\/occurrences\/([^/]+)$/)
  if (seriesMatch) {
    const id = decode(seriesMatch[1])
    const occurrenceNo = decode(seriesMatch[2])
    if (method === 'GET') return respond(seriesOccurrence(id, occurrenceNo))
    const event = find(events, id)
    if (method === 'PATCH') {
      Object.assign(event, body.changes || {})
      touch(event)
      return respond({ seriesId: id, revision: event.revision })
    }
    if (method === 'DELETE') {
      remove(events, id)
      dropRelations({ type: 'CALENDAR_SERIES', id })
      return respond({ target: { type: 'CALENDAR_SERIES', id } })
    }
  }

  const eventMatch = path.match(/^\/calendar\/events\/([^/]+)$/)
  if (eventMatch) {
    const id = decode(eventMatch[1])
    const event = find(events, id)
    if (method === 'GET') return respond(event)
    if (method === 'PATCH') {
      for (const key of ['title', 'description', 'date', 'startTime', 'endTime', 'allDay', 'recurrence', 'reminder']) {
        if (Object.hasOwn(body, key)) event[key] = body[key]
      }
      return respond(touch(event))
    }
    if (method === 'DELETE') {
      remove(events, id)
      dropRelations({ type: 'CALENDAR_EVENT', id })
      return respond(null)
    }
  }

  if (path === '/notes') {
    if (method === 'GET') return respond(page(notes))
    if (method === 'POST') {
      const timestamp = now()
      const note = {
        id: nextId('note'), title: body.title, revision: '1', description: body.description || '',
        createdAt: timestamp, updatedAt: timestamp, body: body.body || [],
      }
      notes.push(note)
      return respond(note)
    }
  }

  const noteMatch = path.match(/^\/notes\/([^/]+)$/)
  if (noteMatch) {
    const id = decode(noteMatch[1])
    const note = find(notes, id)
    if (method === 'GET') return respond(note)
    if (method === 'PATCH') {
      for (const key of ['title', 'body', 'description']) {
        if (Object.hasOwn(body, key)) note[key] = body[key]
      }
      return respond(touch(note))
    }
    if (method === 'DELETE') {
      remove(notes, id)
      dropRelations({ type: 'NOTE', id })
      return respond(null)
    }
  }

  if (path === '/relations') {
    if (method === 'GET') {
      const items = relations.filter((item) => [item.left, item.right].some((ref) => ref.type === query.type && ref.id === query.id))
        .map((relation) => ({ relation, otherEndpointState: 'ACTIVE' }))
      return respond(page(items))
    }
    if (method === 'POST') {
      createRelations(body.left, [body.right])
      return respond(relations.at(-1))
    }
  }
  const relationMatch = path.match(/^\/relations\/([^/]+)$/)
  if (relationMatch && method === 'DELETE') {
    remove(relations, decode(relationMatch[1]))
    return respond(null)
  }

  if (path === '/search' && method === 'GET') return respond(page(search(query)))
  if (path === '/notifications' && method === 'GET') return respond(page([]))
  if (['/library', '/assets', '/recycle-bin'].includes(path) && method === 'GET') return respond(page([]))

  fail(`Mock 暂未实现 ${method} ${path}`, 404, 'NOT_FOUND')
}
