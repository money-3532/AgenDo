import { formatDateCN, TODAY_KEY } from '@/utils/date'
import { DEFAULT_LIST, getCalendar, getTodos, readEntry } from './entries'
import { getNotes } from './notes'
import { logout as endSession, readPages, readSession, request, signIn } from './http'

export { createEntry, deleteEntry, getCalendar, getTodos, toggleTodo, updateEntry } from './entries'
export { getNote, getNotes, saveNote } from './notes'

const displayUser = ({ id, username }) => ({
  id, name: username, short_name: username.slice(0, 2), workspace: '个人工作空间',
})

export const getCurrentUser = async () => displayUser((await readSession()).user)

export async function login({ email, identifier = email, method = 'username', password } = {}) {
  const value = method === 'username' ? identifier?.replace(/^ +| +$/g, '') : identifier?.trim()
  if (!value || !password) throw new Error('请输入账号和密码')
  const session = await signIn({ [method]: value, password })
  return { user: displayUser(session.user) }
}

export async function logout() {
  return endSession()
}

const refTypes = { todo: 'TODO', event: 'CALENDAR_EVENT', series: 'CALENDAR_SERIES', note: 'NOTE', asset: 'ASSET' }
const toRef = (key) => {
  const [kind, id] = key.split(':')
  if (!refTypes[kind] || !id) throw new Error('请先保存条目')
  return { type: refTypes[kind], id }
}
export const refKey = (ref, occurrenceNo) => {
  const kind = Object.keys(refTypes).find((key) => refTypes[key] === ref.type)
  if (kind === 'series') return occurrenceNo ? `series:${ref.id}:${occurrenceNo}` : null
  return kind ? kind + ':' + ref.id : null
}
const matches = (left, right) => left.type === right.type && left.id === right.id

async function linkedEntries(ref) {
  const items = await readPages('/relations', ref)
  return items.filter((item) => item.relation && item.otherEndpointState === 'ACTIVE').map(({ relation }) => ({
    relationId: relation.id,
    other: matches(ref, relation.left) ? relation.right : relation.left,
  }))
}

export async function getEntry(id) {
  const entry = await readEntry(id)
  const links = await linkedEntries(toRef(id))
  const related_refs = (await Promise.all(links.map(async ({ other }) => {
    const key = refKey(other)
    if (!key || !['TODO', 'NOTE', 'CALENDAR_EVENT'].includes(other.type)) return null
    try {
      const linked = await readEntry(key)
      return { id: key, type: linked.type, title: linked.title }
    } catch (error) {
      if (error.status !== 404) throw error
      return null
    }
  }))).filter(Boolean)
  return { ...entry, related_refs, linked_notes: [] }
}

export async function setEntryRelatedRefs(id, refs = []) {
  const left = toRef(id)
  const desired = refs.map((ref) => toRef(ref.id))
  const existing = await linkedEntries(left)
  for (const right of desired) {
    if (!existing.some(({ other }) => matches(other, right))) {
      await request('/relations', { method: 'POST', body: { left, right } })
    }
  }
  for (const { relationId, other } of existing) {
    if (['TODO', 'NOTE'].includes(other.type) && !desired.some((right) => matches(other, right))) {
      await request('/relations/' + encodeURIComponent(relationId), { method: 'DELETE' })
    }
  }
  return getEntry(id)
}

export async function getWorkspaceMeta() {
  const [user, { nav_counts }, { entries: notes }] = await Promise.all([
    getCurrentUser(), getCalendar(), getNotes(),
  ])
  return { user, tags: [], tag_counts: {}, nav_counts: { ...nav_counts, notes: notes.length }, todo_lists: [DEFAULT_LIST] }
}

export async function getSidebarSummary() {
  const [user, calendar, { entries: todos }, { entries: notes }] = await Promise.all([
    getCurrentUser(), getCalendar({ include_completed: true }), getTodos(), getNotes(),
  ])
  const events = calendar.entries.filter((entry) => entry.type === 'event')
  const todayTodos = todos.filter((entry) => entry.detail.deadline?.date === TODAY_KEY)
  const nextEvent = events.find((entry) => new Date(entry.detail.end_at) >= new Date())
  return {
    user, tags: [], tag_counts: {}, nav_counts: { ...calendar.nav_counts, notes: notes.length },
    briefing: {
      date_label: formatDateCN(TODAY_KEY),
      events: events.map((entry) => ({ id: entry.id, title: entry.title, ...entry.detail })),
      next_event: nextEvent ? { ...nextEvent.detail, title: nextEvent.title } : null,
      todo_progress: {
        completed: todayTodos.filter((entry) => entry.completion_status === 'completed').length,
        total: todayTodos.length,
      },
      todos: todayTodos.slice(0, 3).map((entry) => ({
        id: entry.id, title: entry.title, completed: entry.completion_status === 'completed',
      })),
      note: null,
    },
  }
}

export async function searchEntries(q, { type, status, from, to } = {}) {
  const types = ['TODO', 'CALENDAR_EVENT', 'CALENDAR_SERIES', 'NOTE']
  const chosen = type ? [type] : types.filter(item => !status || item === 'TODO').filter(item => !(from || to) || item !== 'NOTE')
  const pages = await Promise.all(chosen.map(item => readPages('/search', {
    type: item, q: q || undefined,
    status: item === 'TODO' ? status || undefined : undefined,
    from: item !== 'NOTE' ? from || undefined : undefined,
    to: item !== 'NOTE' ? to || undefined : undefined,
  })))
  return pages.flat().flatMap(item => {
    const id = refKey(item.ref, item.occurrenceNo)
    return id ? [{ ...item, id }] : []
  })
}

export const getNotifications = query => readPages('/notifications', query)
export const markNotificationRead = (id) => request('/notifications/' + encodeURIComponent(id), {
  method: 'PATCH', body: { read: true },
})

export const dismissNotification = id => request('/notifications/' + encodeURIComponent(id), { method: 'PATCH', body: { dismissed: true } })
