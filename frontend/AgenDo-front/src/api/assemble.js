/**
 * 聚合层：后端把日程 / 待办 / 笔记拆成三类独立资源，前端视图仍需要一个
 * 「按日期归位 + 详情」的聚合形状。这里集中做拼装，mock 与 http 共用。
 */

const asArray = (value) => (Array.isArray(value) ? value : [])

/** 条目 → 详情索引：{ [entryId]: { ...detail, dateKey, sortKey } } */
export const buildDetails = (data = {}) => {
  const entries = asArray(data.entries)
  const events = new Map(asArray(data.calendar_event_details).map((item) => [item.entry_id, item]))
  const todos = new Map(asArray(data.todo_details).map((item) => [item.entry_id, item]))
  const notes = new Map(asArray(data.note_details).map((item) => [item.entry_id, item]))

  const details = {}
  for (const entry of entries) {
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
  }
  return details
}

/** 区间概览：只统计落在区间内的条目，数字与列表同源 */
export const buildOverview = ({ entries = [], details = {}, from = null, to = null } = {}) => {
  const rows = entries.filter((entry) => {
    if (entry.deleted_at) return false
    const key = details[entry.id]?.dateKey || ''
    if (from && key < from) return false
    if (to && key > to) return false
    return true
  })
  const todos = rows.filter((entry) => entry.type === 'todo')
  return {
    range_label: '本月概览',
    event_count: rows.filter((entry) => entry.type === 'event').length,
    todo_count: todos.length,
    note_count: rows.filter((entry) => entry.type === 'note').length,
    todo_completed: todos.filter((entry) => entry.completion_status === 'completed').length,
  }
}

/** 侧栏计数：按当前已加载的条目同源派生 */
export const countByType = (entries = []) => ({
  calendar: entries.filter((entry) => entry.type === 'event' && !entry.deleted_at).length,
  todos: entries.filter((entry) => entry.type === 'todo' && !entry.deleted_at).length,
  notes: entries.filter((entry) => entry.type === 'note' && !entry.deleted_at).length,
})

/** 把三类资源列表拼成前端聚合响应 */
export const assemble = (lists = {}, range = {}) => {
  const entries = asArray(lists.entries)
  const details = buildDetails(lists)
  return {
    entries,
    details,
    overview: buildOverview({ entries, details, ...range }),
    nav_counts: countByType(entries),
    calendar_event_details: asArray(lists.calendar_event_details),
    todo_details: asArray(lists.todo_details),
    note_details: asArray(lists.note_details),
  }
}
