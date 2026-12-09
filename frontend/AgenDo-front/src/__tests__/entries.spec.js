import { afterEach, expect, it, vi } from 'vitest'
import { createEntry, getCalendar, getTodos, searchEntries, toggleTodo } from '@/api'
import { checkEventConflicts, changeTodoState, deleteEntry, updateEntry } from '@/api/entries'

afterEach(() => vi.unstubAllGlobals())

const todo = { id: '12', revision: '4', title: '交稿', status: 'OPEN', priority: 'NORMAL', deadline: { type: 'DATE', date: '2026-12-03' } }

it('创建待办并用最新修订完成它', async () => {
  const calls = []
  const fetch = vi.fn(async (url, options) => {
    calls.push({ url, options })
    if (url.endsWith('/session')) return Response.json({ csrfToken: 'csrf' })
    if (url.endsWith('/state')) return Response.json({ ...todo, revision: '5', status: 'COMPLETED' })
    return Response.json(todo)
  })
  vi.stubGlobal('fetch', fetch)
  const entry = await createEntry({ type: 'todo', title: '交稿', detail: { due_at: '2026-12-03' } })
  expect(entry.id).toBe('todo:12')
  await expect(toggleTodo(entry.id, true)).resolves.toMatchObject({ entry: { completion_status: 'completed' } })
  const createCall = calls.find(({ url }) => url.endsWith('/todos'))
  const stateCall = calls.find(({ url }) => url.endsWith('/state'))
  expect(JSON.parse(createCall.options.body).deadline).toEqual(todo.deadline)
  expect(stateCall.options.headers.get('X-CSRF-Token')).toBe('csrf')
  expect(JSON.parse(stateCall.options.body)).toEqual({ revision: '4', action: 'COMPLETE' })
})

it('待办列表显式声明包含已完成项', async () => {
  let todoUrl
  vi.stubGlobal('fetch', vi.fn(async (url) => {
    if (url.includes('/todos')) {
      todoUrl = url
      return Response.json({ items: [] })
    }
    return Response.json({ csrfToken: 'csrf' })
  }))
  await getTodos()
  expect(new URL(todoUrl, 'https://example.test').searchParams.get('includeCompleted')).toBe('true')
})

it('日历按左闭右开查询，并叠加待办截止日', async () => {
  let occurrenceUrl
  vi.stubGlobal('fetch', vi.fn(async (url) => {
    if (url.includes('/calendar/occurrences')) {
      occurrenceUrl = url
      return Response.json({ items: [{ seriesId: '12', occurrenceNo: '8', date: '2026-12-03', title: '例会' }] })
    }
    return Response.json({ items: [todo] })
  }))
  const result = await getCalendar({ from: '2026-12-03', to: '2026-12-03' })
  expect(result.entries.map((entry) => entry.id)).toEqual(['series:12:8', 'todo:12'])
  expect(occurrenceUrl).toBe('/api/v1/calendar/occurrences?from=2026-12-03&to=2026-12-04')
})

it('用原修订清空截止并提交暂停时间，取消和重开走独立状态命令', async () => {
  const patches = []
  const states = []
  const fetch = vi.fn(async (url, options) => {
    if (url.endsWith('/session')) return Response.json({ csrfToken: 'test' })
    if (options.method === 'PATCH') {
      patches.push(JSON.parse(options.body))
      return Response.json({ ...todo, revision: '5', deadline: null })
    }
    if (url.endsWith('/state')) {
      const body = JSON.parse(options.body)
      states.push(body)
      return Response.json({ ...todo, status: body.action === 'CANCEL' ? 'CANCELED' : 'OPEN' })
    }
    return Response.json(todo)
  })
  vi.stubGlobal('fetch', fetch)
  await updateEntry('todo:12', { revision: '4', detail: { due_at: null, reminder: { mode: 'PAUSED', resumeAt: '2026-12-05T10:00:00.000Z' } } })
  await expect(changeTodoState('todo:12', 'CANCEL', '5')).resolves.toMatchObject({ entry: { completion_status: 'canceled' } })
  await expect(changeTodoState('todo:12', 'REOPEN', '6')).resolves.toMatchObject({ entry: { completion_status: 'pending' } })
  expect(patches[0]).toMatchObject({
    revision: '4', deadline: null, reminder: { mode: 'PAUSED', resumeAt: '2026-12-05T10:00:00.000Z' },
  })
  expect(states.map(({ action, revision }) => [action, revision])).toEqual([['CANCEL', '5'], ['REOPEN', '6']])
})

it('重复日程保留原实例序号、提交所选范围及全天提醒', async () => {
  const event = { seriesId: '9', occurrenceNo: '3', revision: '1', date: '2026-12-03', title: '例会',
    allDay: false, startTime: '09:00', endTime: '10:00', recurrence: { type: 'WEEKLY', weekdays: [4] }, reminder: { type: 'NONE' } }
  const reminder = { type: 'ALL_DAY_AT_TIME', daysBefore: 1, reminderTime: '09:00' }
  const detail = { is_all_day: true, start_at: '2026-12-03', end_at: '2026-12-03', reminder, recurrence: { type: 'WEEKLY', weekdays: [2, 4] } }
  let conflictBody
  let patchBody
  let deleteUrl
  const fetch = vi.fn(async (url, options) => {
    if (url.endsWith('/session')) return Response.json({ csrfToken: 'test' })
    if (url.endsWith('/conflicts')) {
      conflictBody = JSON.parse(options.body)
      return Response.json({ conflicts: [] })
    }
    if (options.method === 'PATCH') {
      patchBody = JSON.parse(options.body)
      return Response.json({ seriesId: '9', revision: '2' })
    }
    if (options.method === 'DELETE') {
      deleteUrl = url
      return Response.json({ target: { type: 'CALENDAR_SERIES', id: '9' } })
    }
    return Response.json(event)
  })
  vi.stubGlobal('fetch', fetch)
  await checkEventConflicts('series:9:3', detail)
  await updateEntry('series:9:3', { revision: '1', scope: 'THIS_AND_FOLLOWING', detail })
  await deleteEntry('series:9:3', '2', 'ENTIRE_SERIES')
  expect(conflictBody).toEqual({
    date: '2026-12-03', allDay: true, startTime: null, endTime: null, exclude: { seriesId: '9', occurrenceNo: '3' },
  })
  expect(patchBody).toEqual({
    revision: '1', scope: 'THIS_AND_FOLLOWING',
    changes: { allDay: true, startTime: null, endTime: null, reminder, recurrence: detail.recurrence },
  })
  expect(deleteUrl).toBe('/api/v1/calendar/series/9/occurrences/3?revision=2&scope=ENTIRE_SERIES')
})

it('事项搜索不发送空筛选，并按原重复实例打开结果', async () => {
  let searchUrl
  const fetch = vi.fn(async (url) => {
    searchUrl = url
    return Response.json({ items: [{ ref: { type: 'CALENDAR_SERIES', id: '34' }, occurrenceNo: '3' }] })
  })
  vi.stubGlobal('fetch', fetch)
  await expect(searchEntries('', { type: 'CALENDAR_SERIES', status: '', from: '' }))
    .resolves.toMatchObject([{ id: 'series:34:3' }])
  const query = new URL(searchUrl, 'https://example.test').searchParams
  expect(query.has('status')).toBe(false)
  expect(query.has('from')).toBe(false)
  expect(query.get('type')).toBe('CALENDAR_SERIES')
})
