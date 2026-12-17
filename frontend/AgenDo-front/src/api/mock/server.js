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
// JSON 深拷贝：mock 也会接收 Pinia 的响应式对象，structuredClone 无法克隆 Proxy
const copy = (value) => (value === undefined ? undefined : JSON.parse(JSON.stringify(value)))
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

function addTodo(body) {
  const timestamp = now()
  const todo = {
    id: nextId('todo'), title: body.title, revision: '1', description: body.description || '',
    createdAt: timestamp, updatedAt: timestamp, status: 'OPEN', deadline: body.deadline || null,
    priority: body.priority || 'NORMAL', reminder: body.reminder || { mode: 'ENABLED' },
  }
  todos.push(todo)
  return todo
}

function addEvent(body) {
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
  if (!recurrence) return { event, view: event }
  // 重复日程返回系列资源：seriesId + 首次发生的 occurrenceNo
  const [first] = eachOccurrence(event, null, null)
  if (!first) fail('重复规则无法生成日程', 400)
  return { event, view: occurrenceOn(event, first.date, first.occurrenceNo) }
}

function addNote(body) {
  const timestamp = now()
  const note = {
    id: nextId('note'), title: body.title, revision: '1', description: body.description || '',
    createdAt: timestamp, updatedAt: timestamp, body: body.body || [],
  }
  notes.push(note)
  return note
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
    if (method === 'POST') return respond(todoView(addTodo(body)))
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
  if (path === '/calendar/events' && method === 'POST') return respond(addEvent(body).view)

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
    if (method === 'POST') return respond(addNote(body))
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

  if (path === '/uploads' && method === 'POST') {
    return respond({ id: nextId('upload'), interactionId: typeof body?.get === 'function' ? body.get('interactionId') : undefined })
  }

  if (path === '/agent/analyze' && method === 'POST') {
    if (!body?.interactionId) fail('缺少交互编号', 400, 'INVALID_REQUEST')
    const prompt = String(body.prompt || '').trim()
    if (!prompt || prompt.length > 20_000) fail('请输入 1 至 20,000 个字符', 422, 'VALIDATION_FAILED')
    return respond(analyze(prompt, body.input))
  }

  if (path === '/operations' && method === 'POST') {
    if (!body?.steps) fail('缺少步骤', 400, 'INVALID_REQUEST')
    return respond(operationView(newOperation(body.steps)))
  }

  const operationMatch = path.match(/^\/operations\/([^/]+)(?:\/(plan|confirm|stop|retry|undo-preview|undo-confirm|close-shortcut))?$/)
  if (operationMatch) {
    const operation = findOperation(decode(operationMatch[1]))
    const action = operationMatch[2]
    if (!action && method === 'GET') return respond(operationView(operation))
    if (action === 'plan' && method === 'PUT') return respond(updatePlan(operation, body))
    if (method === 'POST') {
      if (action === 'confirm') return respond(confirmOperation(operation, body))
      if (action === 'stop') return respond(stopOperation(operation, body))
      if (action === 'retry') return respond(retryOperation(operation, body))
      if (action === 'undo-preview') return respond(previewUndo(operation, body))
      if (action === 'undo-confirm') return respond(confirmUndo(operation, body))
      if (action === 'close-shortcut') return respond(closeShortcut(operation, body))
    }
  }

  fail(`Mock 暂未实现 ${method} ${path}`, 404, 'NOT_FOUND')
}

// ---- 智能任务工作台：分析、计划、执行、撤销 ----

const operationActions = new Set([
  'TODO_CREATE', 'TODO_UPDATE', 'TODO_DELETE', 'TODO_SET_STATE',
  'CALENDAR_CREATE', 'CALENDAR_UPDATE', 'CALENDAR_DELETE',
  'NOTE_CREATE', 'NOTE_UPDATE', 'NOTE_DELETE',
  'ASSET_SAVE', 'ASSET_UPDATE',
  'RELATION_CREATE', 'RELATION_DELETE',
])
const operations = new Map()
const newFingerprint = () => (crypto.randomUUID() + crypto.randomUUID()).replaceAll('-', '')

function cleanLine(line) {
  let text = line.replace(/^\s*(?:[-*•·]|\d+[.、)])\s*/, '').trim()
  const colon = text.search(/[：:]/)
  if (colon >= 0) text = text.slice(colon + 1).trim()
  return text
}

function analyze(prompt, input) {
  if (input?.type === 'UPLOAD') {
    return { kind: 'CLARIFICATION', candidates: [], questions: [{ id: 'q1', text: '已收到文件，请说明要创建或修改什么。' }] }
  }
  const text = input?.type === 'TEXT' ? String(input.text || '') : ''
  const content = [prompt, text].filter(Boolean).join('\n')
  const trimmed = content.trim()
  if (/^(你好|您好|hi|hello)[!！。.,，\s]*$/i.test(trimmed)) {
    return {
      kind: 'NO_ACTION', candidates: [], questions: [],
      message: '你好！我是 AgenDo 助手，可以帮你查看和安排日程、待办和笔记。',
    }
  }
  if (/^(谢谢|thanks)[!！。.,，\s]*$/i.test(trimmed)) {
    return { kind: 'NO_ACTION', candidates: [], questions: [], message: '不客气，有需要随时找我。' }
  }
  const rawLines = content.split(/\n+/).map((item) => item.trim()).filter(Boolean)
  const instruction = rawLines.find((item) => /[：:]$/.test(item) || /^(请|帮我|帮忙|麻烦|把|将)/.test(item))
  const detailLines = rawLines.filter((item) => item !== instruction)
  const titles = (detailLines.length ? detailLines : rawLines)
    .map(cleanLine).filter((item) => item && item.length <= 100).slice(0, 5)
  const kind = /日程|会议|calendar|schedule|约/.test(content) ? 'CALENDAR'
    : /备忘|笔记|note|记录/.test(content) ? 'NOTE'
      : /待办|任务|todo|提醒/.test(content) ? 'TODO'
        : (titles.length > 1 || content.length > 8) ? 'TODO' : null
  if (!kind) {
    return {
      kind: 'CLARIFICATION', candidates: [],
      questions: [{ id: 'q1', text: '请补充要处理的对象，例如“创建待办：提交报告”。' }],
    }
  }
  const source = text ? { excerpt: text.slice(0, 120), paragraph: 1 } : undefined
  let candidates
  if (kind === 'CALENDAR') {
    const title = titles[0] || cleanLine(prompt) || prompt
    candidates = [{ clientId: 'c1', action: 'CALENDAR_CREATE', draft: { title, date: TODAY_KEY, startTime: '09:00', endTime: '10:00', allDay: false } }]
  } else if (kind === 'NOTE') {
    const title = titles[0] || cleanLine(prompt) || prompt
    candidates = [{ clientId: 'c1', action: 'NOTE_CREATE', draft: { title } }]
  } else {
    candidates = (titles.length ? titles : [prompt]).map((title, index) => ({
      clientId: 'c' + (index + 1), action: 'TODO_CREATE', draft: { title, priority: 'NORMAL' },
    }))
  }
  if (candidates.some((candidate) => !candidate.draft.title)) {
    return { kind: 'CLARIFICATION', candidates: [], questions: [{ id: 'q1', text: '请告诉我事项的标题。' }] }
  }
  if (source) candidates = candidates.map((candidate) => ({ ...candidate, source }))
  return { kind: 'CANDIDATES', candidates, questions: [] }
}

function validateSteps(steps) {
  if (!Array.isArray(steps) || steps.length < 1 || steps.length > 50) fail('步骤数量需为 1 至 50 个', 422)
  const byId = new Map()
  for (const step of steps) {
    if (!step || typeof step !== 'object') fail('步骤格式不正确', 422)
    if (typeof step.stepId !== 'string' || !/^[A-Za-z][A-Za-z0-9_-]{0,31}$/.test(step.stepId)) fail('步骤编号格式不正确', 422)
    if (byId.has(step.stepId)) fail('步骤编号不得重复', 422)
    if (!operationActions.has(step.action)) fail('不支持的步骤动作：' + step.action, 422)
    if (!step.args || typeof step.args !== 'object' || Array.isArray(step.args)) fail('步骤参数格式不正确', 422)
    if (!Array.isArray(step.dependsOn)) fail('步骤依赖格式不正确', 422)
    byId.set(step.stepId, step)
  }
  for (const step of steps) {
    for (const dependency of step.dependsOn) {
      if (!byId.has(dependency) || dependency === step.stepId) fail('步骤依赖不合法', 422)
    }
  }
  const visiting = new Set()
  const done = new Set()
  const visit = (id) => {
    if (done.has(id)) return
    if (visiting.has(id)) fail('步骤依赖不能成环', 422)
    visiting.add(id)
    for (const dependency of byId.get(id).dependsOn) visit(dependency)
    visiting.delete(id)
    done.add(id)
  }
  for (const step of steps) visit(step.stepId)
  return copy(steps)
}

function newOperation(steps) {
  const operation = {
    id: nextId('operation'), revision: '1', phase: 'READY', planVersion: 1,
    fingerprint: newFingerprint(), spec: validateSteps(steps),
    steps: steps.map((step) => ({ stepId: step.stepId, status: 'PENDING' })),
    summaries: {}, undoAvailable: false, beforeState: null, undoBatchId: null, undoFingerprint: null,
  }
  operations.set(operation.id, operation)
  return operation
}

function findOperation(id) {
  const operation = operations.get(id)
  if (!operation) fail('操作不存在或已失效', 404, 'RESOURCE_NOT_FOUND')
  return operation
}

function operationView(operation) {
  return {
    id: operation.id, revision: operation.revision, phase: operation.phase,
    planVersion: operation.planVersion, fingerprint: operation.fingerprint,
    steps: operation.steps.map(({ stepId, status, evidence, reason, output }) => ({
      stepId, status,
      ...(evidence ? { evidence } : {}),
      ...(reason ? { reason } : {}),
      ...(output ? { output } : {}),
    })),
    undoAvailable: operation.undoAvailable,
    ...(operation.stopReason ? { stopReason: operation.stopReason } : {}),
  }
}

function updatePlan(operation, body) {
  if (!['DRAFT', 'READY'].includes(operation.phase)) fail('当前计划不可修订', 409, 'REVISION_CONFLICT')
  if (String(body?.revision) !== operation.revision) fail('内容已更新，请刷新后重试', 409, 'REVISION_CONFLICT')
  operation.spec = validateSteps(body.steps)
  operation.steps = body.steps.map((step) => ({ stepId: step.stepId, status: 'PENDING' }))
  operation.phase = 'READY'
  operation.planVersion += 1
  operation.fingerprint = newFingerprint()
  return operationView(operation)
}

function resolveArg(value, outputs) {
  if (Array.isArray(value)) return value.map((item) => resolveArg(item, outputs))
  if (value && typeof value === 'object') {
    if (typeof value.fromStep === 'string') {
      const output = outputs[value.fromStep]
      if (!output?.target) throw new Error('前置步骤结果不可用')
      return output.target.id
    }
    return Object.fromEntries(Object.entries(value).map(([key, item]) => [key, resolveArg(item, outputs)]))
  }
  return value
}

function executeStep(step, outputs) {
  const args = resolveArg(step.args, outputs)
  const changes = args.changes || {}
  switch (step.action) {
    case 'TODO_CREATE': {
      const todo = addTodo(args)
      return { output: { target: { type: 'TODO', id: todo.id }, revision: todo.revision, changed: true }, summary: '创建待办「' + todo.title + '」' }
    }
    case 'TODO_UPDATE': {
      const todo = find(todos, args.id)
      checkRevision(todo, args.revision)
      for (const key of ['title', 'description', 'deadline', 'priority', 'reminder']) {
        if (Object.hasOwn(changes, key)) todo[key] = changes[key]
      }
      touch(todo)
      return { output: { target: { type: 'TODO', id: todo.id }, revision: todo.revision, changed: true }, summary: '更新待办「' + todo.title + '」' }
    }
    case 'TODO_DELETE': {
      const todo = find(todos, args.id)
      checkRevision(todo, args.revision)
      remove(todos, args.id)
      dropRelations({ type: 'TODO', id: args.id })
      return { output: { target: { type: 'TODO', id: args.id }, revision: String(Number(args.revision) + 1), changed: true }, summary: '移除待办「' + todo.title + '」' }
    }
    case 'TODO_SET_STATE': {
      const todo = find(todos, args.id)
      checkRevision(todo, args.revision)
      const target = { COMPLETE: 'COMPLETED', CANCEL: 'CANCELED', REOPEN: 'OPEN' }[args.action]
      if (!target) fail('待办状态操作无效', 422)
      if (target !== 'OPEN' && todo.status !== 'OPEN') fail('请先重开待办，再更改状态', 422, 'INVALID_TRANSITION')
      todo.status = target
      touch(todo)
      return { output: { target: { type: 'TODO', id: todo.id }, revision: todo.revision, changed: true }, summary: '变更待办状态「' + todo.title + '」' }
    }
    case 'CALENDAR_CREATE': {
      const { event, view } = addEvent(args)
      const series = Boolean(event.recurrence)
      return { output: { target: { type: series ? 'CALENDAR_SERIES' : 'CALENDAR_EVENT', id: event.id }, revision: event.revision, changed: true }, summary: '创建日程「' + view.title + '」' }
    }
    case 'CALENDAR_UPDATE': {
      if (args.seriesId) {
        const event = find(events, args.seriesId)
        checkRevision(event, args.revision)
        const scope = args.scope || 'ENTIRE_SERIES'
        const occurrenceNo = Number(args.occurrenceNo)
        if (scope === 'THIS') {
          event.overrides = event.overrides || {}
          event.overrides[occurrenceNo] = { ...event.overrides[occurrenceNo], ...changes }
          touch(event)
        } else if (scope === 'THIS_AND_FOLLOWING') {
          const occurrence = eachOccurrence(event, null, null).find((item) => item.occurrenceNo === occurrenceNo)
          if (!occurrence) fail('未找到该重复日程', 404, 'RESOURCE_NOT_FOUND')
          event.untilDate = occurrence.date
          touch(event)
          const { overrides: _o, exclusions: _e, untilDate: _u, ...base } = event
          const { recurrence: nextRecurrence, ...rest } = changes
          const tail = {
            ...base, ...rest, id: nextId('series'), revision: '1', createdAt: now(), updatedAt: now(),
            date: rest.date || occurrence.date, recurrence: nextRecurrence ?? event.recurrence,
            overrides: {}, exclusions: [], untilDate: null,
          }
          events.push(tail)
          return { output: { target: { type: 'CALENDAR_SERIES', id: tail.id }, revision: tail.revision, changed: true }, summary: '更新日程「' + tail.title + '」（本次及以后）' }
        } else {
          for (const key of ['title', 'description', 'date', 'startTime', 'endTime', 'allDay', 'recurrence', 'reminder']) {
            if (Object.hasOwn(changes, key)) event[key] = changes[key]
          }
          touch(event)
        }
        return { output: { target: { type: 'CALENDAR_SERIES', id: event.id }, revision: event.revision, changed: true }, summary: '更新日程「' + event.title + '」' }
      }
      const event = find(events, args.id)
      checkRevision(event, args.revision)
      for (const key of ['title', 'description', 'date', 'startTime', 'endTime', 'allDay', 'recurrence', 'reminder']) {
        if (Object.hasOwn(changes, key)) event[key] = changes[key]
      }
      touch(event)
      return { output: { target: { type: 'CALENDAR_EVENT', id: event.id }, revision: event.revision, changed: true }, summary: '更新日程「' + event.title + '」' }
    }
    case 'CALENDAR_DELETE': {
      if (args.seriesId) {
        const event = find(events, args.seriesId)
        checkRevision(event, args.revision)
        const scope = args.scope || 'ENTIRE_SERIES'
        const occurrenceNo = Number(args.occurrenceNo)
        if (scope === 'THIS') {
          event.exclusions = event.exclusions || []
          event.exclusions.push(occurrenceNo)
          touch(event)
        } else if (scope === 'THIS_AND_FOLLOWING') {
          const occurrence = eachOccurrence(event, null, null).find((item) => item.occurrenceNo === occurrenceNo)
          if (!occurrence) fail('未找到该重复日程', 404, 'RESOURCE_NOT_FOUND')
          event.untilDate = occurrence.date
          touch(event)
        } else {
          remove(events, args.seriesId)
          dropRelations({ type: 'CALENDAR_SERIES', id: args.seriesId })
        }
        return { output: { target: { type: 'CALENDAR_SERIES', id: args.seriesId }, revision: String(Number(args.revision) + 1), changed: true }, summary: '移除日程「' + event.title + '」' }
      }
      const event = find(events, args.id)
      checkRevision(event, args.revision)
      remove(events, args.id)
      dropRelations({ type: 'CALENDAR_EVENT', id: args.id })
      return { output: { target: { type: 'CALENDAR_EVENT', id: args.id }, revision: String(Number(args.revision) + 1), changed: true }, summary: '移除日程「' + event.title + '」' }
    }
    case 'NOTE_CREATE': {
      const note = addNote(args)
      return { output: { target: { type: 'NOTE', id: note.id }, revision: note.revision, changed: true }, summary: '创建备忘「' + note.title + '」' }
    }
    case 'NOTE_UPDATE': {
      const note = find(notes, args.id)
      checkRevision(note, args.revision)
      for (const key of ['title', 'body', 'description']) {
        if (Object.hasOwn(changes, key)) note[key] = changes[key]
      }
      touch(note)
      return { output: { target: { type: 'NOTE', id: note.id }, revision: note.revision, changed: true }, summary: '更新备忘「' + note.title + '」' }
    }
    case 'NOTE_DELETE': {
      const note = find(notes, args.id)
      checkRevision(note, args.revision)
      remove(notes, args.id)
      dropRelations({ type: 'NOTE', id: args.id })
      return { output: { target: { type: 'NOTE', id: args.id }, revision: String(Number(args.revision) + 1), changed: true }, summary: '移除备忘「' + note.title + '」' }
    }
    case 'RELATION_CREATE': {
      createRelations(args.left, [args.right])
      return { output: { target: relations.at(-1) }, summary: '建立事项关联' }
    }
    case 'RELATION_DELETE': {
      remove(relations, args.id)
      return { output: { target: { type: 'RELATION', id: args.id } }, summary: '解除事项关联' }
    }
    default:
      fail('Mock 暂不支持文件操作', 422, 'VALIDATION_FAILED')
  }
}

function runOperation(operation) {
  const outputs = Object.fromEntries(operation.steps
    .filter((row) => row.status === 'SUCCEEDED' && row.output)
    .map((row) => [row.stepId, row.output]))
  for (const step of operation.spec) {
    const row = operation.steps.find((item) => item.stepId === step.stepId)
    if (!row || !['PENDING', 'RUNNING'].includes(row.status)) continue
    const blocked = step.dependsOn.some((id) => operation.steps.find((item) => item.stepId === id)?.status !== 'SUCCEEDED')
    if (blocked) {
      Object.assign(row, { status: 'SKIPPED', reason: '前置步骤未完成' })
      continue
    }
    row.status = 'RUNNING'
    try {
      const result = executeStep(step, outputs)
      Object.assign(row, { status: 'SUCCEEDED', evidence: 'COMMITTED', output: result.output })
      operation.summaries[step.stepId] = result.summary
    } catch (error) {
      Object.assign(row, { status: 'FAILED', evidence: 'NOT_COMMITTED', reason: error.message || '执行失败' })
    }
  }
  operation.undoAvailable = operation.steps.some((row) => row.status === 'SUCCEEDED')
  operation.phase = 'FINISHED'
}

function confirmOperation(operation, body) {
  if (operation.phase !== 'READY') fail('当前计划不可确认', 409, 'PLAN_CHANGED')
  if (String(body?.revision) !== operation.revision) fail('内容已更新，请刷新后重试', 409, 'REVISION_CONFLICT')
  if (body.planVersion !== operation.planVersion || body.fingerprint !== operation.fingerprint) {
    fail('计划已变化，请重新预览', 409, 'PLAN_CHANGED')
  }
  operation.beforeState = {
    todos: copy(todos), events: copy(events), notes: copy(notes), relations: copy(relations),
  }
  operation.phase = 'RUNNING'
  operation.revision = String(Number(operation.revision) + 1)
  for (const row of operation.steps) {
    if (row.status === 'PENDING') delete row.reason
  }
  runOperation(operation)
  return { operationId: operation.id, revision: operation.revision, phase: operation.phase }
}

function stopOperation(operation, body) {
  if (!['READY', 'RUNNING', 'RECONCILING'].includes(operation.phase)) fail('当前计划不可终止', 409, 'REVISION_CONFLICT')
  if (String(body?.revision) !== operation.revision) fail('内容已更新，请刷新后重试', 409, 'REVISION_CONFLICT')
  for (const row of operation.steps) {
    if (['PENDING', 'RUNNING'].includes(row.status)) Object.assign(row, { status: 'SKIPPED', reason: '已终止' })
  }
  operation.phase = 'FINISHED'
  operation.stopReason = '已终止未执行的步骤'
  operation.revision = String(Number(operation.revision) + 1)
  return { operationId: operation.id, revision: operation.revision, phase: operation.phase }
}

function retryOperation(operation, body) {
  if (String(body?.revision) !== operation.revision) fail('内容已更新，请刷新后重试', 409, 'REVISION_CONFLICT')
  if (body.planVersion !== operation.planVersion) fail('计划已变化，请重新预览', 409, 'PLAN_CHANGED')
  const retryable = operation.steps.filter((row) => ['FAILED', 'SKIPPED'].includes(row.status))
  if (!retryable.length) fail('没有可重试的步骤', 422, 'VALIDATION_FAILED')
  for (const row of retryable) {
    Object.assign(row, { status: 'PENDING' })
    delete row.reason
    delete row.evidence
    delete row.output
  }
  operation.phase = 'RUNNING'
  operation.revision = String(Number(operation.revision) + 1)
  runOperation(operation)
  return { operationId: operation.id, revision: operation.revision, phase: operation.phase }
}

function previewUndo(operation, body) {
  if (!operation.undoAvailable || !operation.beforeState) fail('当前没有可撤销的变更', 409, 'UNDO_CONFLICT')
  if (String(body?.revision) !== operation.revision) fail('内容已更新，请刷新后重试', 409, 'REVISION_CONFLICT')
  operation.undoBatchId = String(Number(operation.undoBatchId || 0) + 1)
  operation.undoFingerprint = newFingerprint()
  const steps = []
  const conflicts = []
  for (const row of operation.steps) {
    if (row.status !== 'SUCCEEDED' || !row.output?.target) continue
    const target = row.output.target
    const exists = target.type === 'TODO' ? todos.some((item) => item.id === target.id)
      : target.type === 'NOTE' ? notes.some((item) => item.id === target.id)
        : ['CALENDAR_EVENT', 'CALENDAR_SERIES'].includes(target.type) ? events.some((item) => item.id === target.id)
          : true
    steps.push({ stepId: row.stepId, target, summary: operation.summaries[row.stepId] || '撤销变更' })
    if (!exists) conflicts.push({ target, code: 'TARGET_MISSING', message: '目标已不存在，无法撤销' })
  }
  return { undoBatchId: operation.undoBatchId, revision: operation.revision, fingerprint: operation.undoFingerprint, steps, conflicts }
}

function confirmUndo(operation, body) {
  if (!operation.beforeState) fail('当前没有可撤销的变更', 409, 'UNDO_CONFLICT')
  if (String(body?.revision) !== operation.revision) fail('内容已更新，请刷新后重试', 409, 'REVISION_CONFLICT')
  if (body.undoBatchId !== operation.undoBatchId || body.fingerprint !== operation.undoFingerprint) {
    fail('撤销预览已变化，请重新预览', 409, 'UNDO_CONFLICT')
  }
  todos.splice(0, todos.length, ...copy(operation.beforeState.todos))
  events.splice(0, events.length, ...copy(operation.beforeState.events))
  notes.splice(0, notes.length, ...copy(operation.beforeState.notes))
  relations.splice(0, relations.length, ...copy(operation.beforeState.relations))
  operation.undoAvailable = false
  operation.undoFingerprint = null
  operation.phase = 'FINISHED'
  operation.revision = String(Number(operation.revision) + 1)
  return { operationId: operation.id, revision: operation.revision, phase: operation.phase }
}

function closeShortcut(operation, body) {
  if (String(body?.revision) !== operation.revision) fail('内容已更新，请刷新后重试', 409, 'REVISION_CONFLICT')
  operation.undoAvailable = false
  return null
}
