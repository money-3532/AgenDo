import {
  currentUser,
  entries as seedEntries,
  calendar_event_details as seedEventDetails,
  todo_details as seedTodoDetails,
  note_blocks as seedNoteBlocks,
} from './agendo'
import { addDays, parseDateKey, TODAY_KEY, toDateKey } from '@/utils/date'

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

function checkRevision(resource, revision) {
  if (revision != null && String(revision) !== resource.revision) {
    fail('内容已更新，请刷新后重试', 409, 'REVISION_CONFLICT')
  }
}

function occurrenceOn(event, date, occurrenceNo) {
  const { overrides, exclusions: _exclusions, untilDate: _untilDate, ...rest } = event
  const override = overrides?.[occurrenceNo] || {}
  return { ...rest, ...override, seriesId: event.id, occurrenceNo: String(occurrenceNo), date: override.date || date }
}

function weekdayOf(date) {
  return (parseDateKey(date).getDay() + 6) % 7 + 1
}

function normalizeRecurrence(recurrence, date) {
  if (recurrence.type === 'WEEKLY' && !recurrence.weekdays?.length) {
    return { ...recurrence, weekdays: [weekdayOf(date)] }
  }
  if (recurrence.type === 'MONTHLY' && !recurrence.dayOfMonth) {
    return { ...recurrence, dayOfMonth: Number(date.slice(-2)) }
  }
  return recurrence
}

function matchesRecurrence(event, date) {
  const rule = event.recurrence
  if (!rule) return false
  if (rule.type === 'DAILY') return true
  if (rule.type === 'WEEKLY') return (rule.weekdays?.length ? rule.weekdays : [weekdayOf(date)]).includes(weekdayOf(date))
  if (rule.type === 'MONTHLY') return Number(date.slice(-2)) === rule.dayOfMonth
  return false
}

/** 按重复规则展开系列，occurrenceNo 从 1 开始（与后端一致） */
function eachOccurrence(event, from, to) {
  const result = []
  const end = to || toDateKey(addDays(parseDateKey(event.date), 400))
  let date = event.date
  let occurrenceNo = 0
  while (date < end) {
    if (matchesRecurrence(event, date)) {
      occurrenceNo += 1
      if (!event.exclusions?.includes(occurrenceNo) && (!event.untilDate || date < event.untilDate)
        && (!from || date >= from)) {
        result.push({ date, occurrenceNo })
      }
    }
    if (occurrenceNo > 400) break
    date = toDateKey(addDays(parseDateKey(date), 1))
  }
  return result
}

function occurrences(from, to) {
  const result = []
  for (const event of events) {
    if (!event.recurrence) {
      if ((!from || event.date >= from) && (!to || event.date < to)) result.push(event)
      continue
    }
    for (const item of eachOccurrence(event, from, to)) result.push(occurrenceOn(event, item.date, item.occurrenceNo))
  }
  return result
}

function seriesOccurrence(id, occurrenceNo) {
  const event = find(events, id)
  const target = eachOccurrence(event, null, null).find((item) => item.occurrenceNo === Number(occurrenceNo))
  if (!target) fail('未找到该重复日程', 404, 'NOT_FOUND')
  return occurrenceOn(event, target.date, target.occurrenceNo)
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
      checkRevision(todo, body.revision)
      const statuses = { COMPLETE: 'COMPLETED', REOPEN: 'OPEN', CANCEL: 'CANCELED' }
      const target = statuses[body.action]
      if (!target) fail('待办状态操作无效', 400, 'INVALID_REQUEST')
      if (todo.status === target) return respond(todoView(todo))
      if (target !== 'OPEN' && todo.status !== 'OPEN') fail('请先重开待办，再更改状态', 422, 'INVALID_TRANSITION')
      todo.status = target
      return respond(todoView(touch(todo)))
    }
    if (method === 'GET') return respond(todoView(todo))
    if (method === 'PATCH') {
      checkRevision(todo, body.revision)
      for (const key of ['title', 'description', 'deadline', 'priority', 'reminder']) {
        if (Object.hasOwn(body, key)) todo[key] = body[key]
      }
      return respond(todoView(touch(todo)))
    }
    if (method === 'DELETE') {
      checkRevision(todo, query.revision)
      remove(todos, id)
      dropRelations({ type: 'TODO', id })
      return respond(null)
    }
  }

  if (path === '/calendar/occurrences' && method === 'GET') return respond(page(occurrences(query.from, query.to)))
  if (path === '/calendar/conflicts' && method === 'POST') return respond({ conflicts: [] })
  if (path === '/calendar/events' && method === 'POST') {
    const timestamp = now()
    const recurrence = body.recurrence ? normalizeRecurrence(body.recurrence, body.date || TODAY_KEY) : null
    const event = {
      id: nextId(recurrence ? 'series' : 'event'), title: body.title, revision: '1', description: body.description || '',
      createdAt: timestamp, updatedAt: timestamp, date: body.date || TODAY_KEY,
      startTime: body.allDay ? null : body.startTime || '09:00', endTime: body.allDay ? null : body.endTime || '10:00',
      allDay: Boolean(body.allDay), recurrence, reminder: body.reminder || { type: 'NONE' },
      ...(recurrence ? { overrides: {}, exclusions: [], untilDate: null } : {}),
    }
    events.push(event)
    createRelations({ type: recurrence ? 'CALENDAR_SERIES' : 'CALENDAR_EVENT', id: event.id }, body.links)
    if (recurrence) {
      // 重复日程返回系列资源：seriesId + 首次发生的 occurrenceNo
      const [first] = eachOccurrence(event, null, null)
      if (!first) fail('重复规则无法生成日程', 400)
      return respond(occurrenceOn(event, first.date, first.occurrenceNo))
    }
    return respond(event)
  }

  const seriesMatch = path.match(/^\/calendar\/series\/([^/]+)\/occurrences\/([^/]+)$/)
  if (seriesMatch) {
    const id = decode(seriesMatch[1])
    const occurrenceNo = Number(decode(seriesMatch[2]))
    const event = find(events, id)
    if (method === 'GET') return respond(seriesOccurrence(id, occurrenceNo))
    const target = eachOccurrence(event, null, null).find((item) => item.occurrenceNo === occurrenceNo)
    if (!target) fail('未找到该重复日程', 404, 'NOT_FOUND')
    if (method === 'PATCH') {
      checkRevision(event, body.revision)
      const scope = body.scope || 'ENTIRE_SERIES'
      const changes = body.changes || {}
      if (scope === 'THIS') {
        event.overrides = event.overrides || {}
        event.overrides[occurrenceNo] = { ...event.overrides[occurrenceNo], ...changes }
        touch(event)
        return respond({ seriesId: id, revision: event.revision })
      }
      if (scope === 'THIS_AND_FOLLOWING') {
        // 截断原系列，并从本次开始创建一个应用了新字段的新系列
        event.untilDate = target.date
        touch(event)
        const { overrides: _overrides, exclusions: _exclusions, untilDate: _untilDate, ...base } = event
        const { recurrence, ...rest } = changes
        const tail = {
          ...base, ...rest, id: nextId('series'), revision: '1', createdAt: now(), updatedAt: now(),
          date: rest.date || target.date, recurrence: recurrence ?? event.recurrence,
          overrides: {}, exclusions: [], untilDate: null,
        }
        events.push(tail)
        return respond({ seriesId: tail.id, revision: tail.revision })
      }
      for (const key of ['title', 'description', 'date', 'startTime', 'endTime', 'allDay', 'recurrence', 'reminder']) {
        if (Object.hasOwn(changes, key)) event[key] = changes[key]
      }
      touch(event)
      return respond({ seriesId: id, revision: event.revision })
    }
    if (method === 'DELETE') {
      checkRevision(event, query.revision)
      const scope = query.scope || 'ENTIRE_SERIES'
      if (scope === 'THIS') {
        event.exclusions = event.exclusions || []
        event.exclusions.push(occurrenceNo)
        touch(event)
        return respond({ target: { type: 'CALENDAR_SERIES', id } })
      }
      if (scope === 'THIS_AND_FOLLOWING') {
        event.untilDate = target.date
        touch(event)
        return respond({ target: { type: 'CALENDAR_SERIES', id } })
      }
      remove(events, id)
      dropRelations({ type: 'CALENDAR_SERIES', id })
      return respond(null)
    }
  }

  const eventMatch = path.match(/^\/calendar\/events\/([^/]+)$/)
  if (eventMatch) {
    const id = decode(eventMatch[1])
    const event = find(events, id)
    if (method === 'GET') return respond(event)
    if (method === 'PATCH') {
      checkRevision(event, body.revision)
      for (const key of ['title', 'description', 'date', 'startTime', 'endTime', 'allDay', 'recurrence', 'reminder']) {
        if (Object.hasOwn(body, key)) event[key] = body[key]
      }
      return respond(touch(event))
    }
    if (method === 'DELETE') {
      checkRevision(event, query.revision)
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
      checkRevision(note, body.revision)
      for (const key of ['title', 'body', 'description']) {
        if (Object.hasOwn(body, key)) note[key] = body[key]
      }
      return respond(touch(note))
    }
    if (method === 'DELETE') {
      checkRevision(note, query.revision)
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
