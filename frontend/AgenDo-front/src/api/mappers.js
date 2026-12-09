/**
 * 契约适配层：后端 DTO ↔ 前端当前视图模型（entries 旧模型）双向映射。
 *
 * 页面与 store 继续消费旧结构，切换真实接口时字段差异只在这里处理：
 * - 命名：snake_case ↔ camelCase
 * - 日历：start_at / end_at / is_all_day ↔ date + allDay + startTime + endTime
 * - 待办：due_at / completion_status ↔ deadline + status
 * - 笔记：note_blocks ↔ body(Node[])，Run 的 marks 承载加粗
 *
 * 后端 DTO 定义见 docs/api/Agendo_Backend_API.md「DTO」章节。
 * 时间统一按 +08:00 业务时区处理。
 */

const TIMEZONE = '+08:00'
const DEFAULT_START = '09:00'
const DEFAULT_END = '10:00'

export const PRIORITY_TO_API = {
  normal: 'NORMAL',
  urgent: 'URGENT',
  important: 'IMPORTANT',
  later: 'DEFERABLE',
}

export const PRIORITY_FROM_API = {
  NORMAL: 'normal',
  URGENT: 'urgent',
  IMPORTANT: 'important',
  DEFERABLE: 'later',
}

/** ISO 时间串 → { date: 'YYYY-MM-DD', time: 'HH:mm' }；非 ISO 返回空串 */
export const splitDateTime = (value) => {
  if (!value) return { date: '', time: '' }
  const matched = String(value).match(/^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})/)
  if (!matched) return { date: '', time: '' }
  return { date: matched[1], time: matched[2] }
}

/** 业务日 + 时刻 → ISO 时间串 */
export const joinDateTime = (date, time = DEFAULT_START) => (date ? `${date}T${time}:00${TIMEZONE}` : null)

/** 完成状态 → 状态机动作 */
export const actionFromCompleted = (completed) => (completed ? 'COMPLETE' : 'REOPEN')

const baseEntry = (dto, type, now) => ({
  id: String(dto?.id ?? ''),
  type,
  title: dto?.title ?? '',
  description: dto?.description ?? '',
  version: Number(dto?.revision ?? 1) || 1,
  deleted_at: null,
  created_at: now,
  updated_at: now,
})

/* ------------------------------- 待办 ------------------------------- */

/** 视图模型 → Todo DTO（对齐 API-05 / API-07） */
export const todoFromView = (entry, detail = {}) => {
  const { date, time } = splitDateTime(detail?.due_at)
  const completed = entry?.completion_status === 'completed'
  const hasTime = Boolean(date && time && time !== '00:00')
  return {
    id: entry?.id ?? '',
    revision: String(entry?.version ?? 1),
    title: entry?.title ?? '',
    description: entry?.description || null,
    deadline: date ? (hasTime ? { type: 'DATETIME', date, time } : { type: 'DATE', date }) : null,
    priority: PRIORITY_TO_API[detail?.priority] || 'NORMAL',
    reminder: { mode: 'ENABLED' },
    effectiveReminderMode: 'ENABLED',
    status: completed ? 'COMPLETED' : 'OPEN',
    displayStatus: completed ? 'COMPLETED' : 'OPEN',
  }
}

/** Todo DTO → 视图模型：{ entry, todo_detail } */
export const todoToView = (dto = {}, { now = new Date().toISOString() } = {}) => {
  const deadline = dto.deadline || null
  const dueAt = deadline?.date
    ? joinDateTime(deadline.date, deadline.type === 'DATETIME' ? deadline.time || DEFAULT_START : '00:00')
    : null
  const completed = dto.status === 'COMPLETED' || dto.displayStatus === 'COMPLETED'
  const entry = baseEntry(dto, 'todo', now)
  return {
    entry: {
      ...entry,
      completion_status: completed ? 'completed' : 'pending',
      related_refs: [],
      imported_dates: [],
      imported_to_todos: false,
    },
    todo_detail: {
      entry_id: entry.id,
      due_at: dueAt,
      completed_at: completed ? now : null,
      priority: PRIORITY_FROM_API[dto.priority] || 'normal',
    },
  }
}

/* ------------------------------- 日程 ------------------------------- */

export const recurrenceFromRule = (rule) => {
  if (!rule) return null
  const text = String(rule).toUpperCase()
  if (text.includes('FREQ=DAILY')) return { type: 'DAILY' }
  if (text.includes('FREQ=WEEKLY')) return { type: 'WEEKLY' }
  if (text.includes('FREQ=MONTHLY')) return { type: 'MONTHLY' }
  return null
}

const recurrenceToRule = (recurrence) => {
  if (!recurrence?.type) return null
  const byType = { DAILY: 'FREQ=DAILY', WEEKLY: 'FREQ=WEEKLY', MONTHLY: 'FREQ=MONTHLY' }
  const rule = byType[recurrence.type]
  if (!rule) return null
  const weekdays = (recurrence.weekdays || []).join(',')
  return `${rule}${recurrence.type === 'WEEKLY' && weekdays ? `;BYDAY=${weekdays}` : ''}`
}

/** 视图模型 → Event DTO（对齐 API-09 / API-11） */
export const eventFromView = (entry, detail = {}) => {
  const start = splitDateTime(detail?.start_at)
  const end = splitDateTime(detail?.end_at)
  const allDay = Boolean(detail?.is_all_day)
  return {
    id: entry?.id ?? '',
    revision: String(entry?.version ?? 1),
    title: entry?.title ?? '',
    date: start.date,
    allDay,
    startTime: allDay ? null : start.time || null,
    endTime: allDay ? null : end.time || null,
    description: entry?.description || null,
    location: detail?.location ?? null,
    recurrence: recurrenceFromRule(detail?.recurrence_rule),
    reminder:
      detail?.reminder_minutes === null || detail?.reminder_minutes === undefined
        ? { type: 'NONE' }
        : { type: 'BEFORE_MINUTES', value: detail.reminder_minutes },
  }
}

/** Event DTO → 视图模型：{ entry, calendar_event_detail } */
export const eventToView = (dto = {}, { now = new Date().toISOString() } = {}) => {
  const allDay = Boolean(dto.allDay)
  const date = dto.date || ''
  const startAt = date ? joinDateTime(date, allDay ? '00:00' : dto.startTime || DEFAULT_START) : null
  const endAt = date
    ? joinDateTime(date, allDay ? '23:59' : dto.endTime || dto.startTime || DEFAULT_END)
    : null
  const entry = baseEntry(dto, 'event', now)
  return {
    entry: {
      ...entry,
      completion_status: null,
      related_refs: [],
      imported_dates: [],
      imported_to_todos: false,
    },
    calendar_event_detail: {
      entry_id: entry.id,
      start_at: startAt,
      end_at: endAt,
      is_all_day: allDay,
      timezone: 'Asia/Shanghai',
      recurrence_rule: recurrenceToRule(dto.recurrence),
      series_id: dto.seriesId ?? null,
      reminder_minutes: dto.reminder?.value ?? null,
      location: dto.location ?? null,
    },
  }
}

/* ------------------------------- 笔记 ------------------------------- */

const textOfRuns = (runs = []) => runs.map((run) => run.text ?? '').join('')

/** note_blocks 单块 → Node（后端无标题/分割线/引用类型，降级为 PARAGRAPH） */
const nodeFromBlock = (block) => {
  const text = block?.content ?? ''
  switch (block?.block_type) {
    case 'todo':
      return { type: 'CHECKLIST', items: [{ runs: [{ text }], checked: Boolean(block.checked) }] }
    case 'bullet':
      return { type: 'LIST', ordered: false, items: [{ runs: [{ text }] }] }
    case 'heading':
      return { type: 'PARAGRAPH', runs: [{ text, marks: ['BOLD'] }] }
    case 'divider':
      return { type: 'PARAGRAPH', runs: [] }
    default:
      return { type: 'PARAGRAPH', runs: text ? [{ text }] : [] }
  }
}

/** 视图模型 → Note DTO（对齐 API-13 / API-15，整篇覆盖） */
export const noteFromView = (entry, blocks = []) => ({
  id: entry?.id ?? '',
  revision: String(entry?.version ?? 1),
  title: entry?.title ?? '',
  body: blocks.map(nodeFromBlock),
})

/** Note DTO → 视图模型：{ entry, note_detail, blocks } */
export const noteToView = (dto = {}, { now = new Date().toISOString() } = {}) => {
  const blocks = []
  const push = (block) => {
    const order = blocks.length + 1
    blocks.push({
      id: `${dto?.id ?? 'note'}-block-${order}`,
      note_entry_id: String(dto?.id ?? ''),
      indent: 0,
      sort_order: order,
      checked: null,
      ...block,
    })
  }

  for (const node of Array.isArray(dto.body) ? dto.body : []) {
    if (node.type === 'CHECKLIST') {
      for (const item of node.items || []) {
        push({ block_type: 'todo', content: textOfRuns(item.runs), checked: Boolean(item.checked) })
      }
    } else if (node.type === 'LIST') {
      for (const item of node.items || []) {
        push({ block_type: 'bullet', content: textOfRuns(item.runs) })
      }
    } else if (node.type === 'ATTACHMENT') {
      push({ block_type: 'text', content: node.assetId ? `[附件 ${node.assetId}]` : '' })
    } else {
      const runs = node.runs || []
      const bold = runs.length > 0 && runs.every((run) => (run.marks || []).includes('BOLD'))
      push({ block_type: bold ? 'heading' : 'text', content: textOfRuns(runs) })
    }
  }

  const text = blocks
    .map((block) => block.content)
    .filter(Boolean)
    .join('\n')
  const entry = baseEntry(dto, 'note', now)
  return {
    entry: {
      ...entry,
      description: text,
      completion_status: null,
      related_refs: [],
      imported_dates: [],
      imported_to_todos: false,
    },
    note_detail: {
      entry_id: entry.id,
      content_json: { type: 'doc', text },
      content_text: text,
    },
    blocks,
  }
}

/* ------------------------------- 会话 ------------------------------- */

/**
 * Session DTO → 前端用户视图。
 * 后端 User 只有 id / username，姓名、邮箱、空间名暂无来源，接入时需确认是否补字段。
 */
export const sessionToUser = (session = {}) => {
  const username = session?.user?.username ?? ''
  return {
    id: String(session?.user?.id ?? ''),
    name: username,
    short_name: username.slice(0, 1),
    workspace: '',
    email: '',
  }
}
