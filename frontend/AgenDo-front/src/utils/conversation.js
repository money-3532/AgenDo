import {
  addDays,
  formatDateCN,
  formatDateWithWeekday,
  formatEventTimeRange,
  formatTime,
  getBusinessClock,
  parseDateKey,
  toDateKey,
  TODAY_KEY,
} from '@/utils/date'

const CN_DIGITS = { 零: 0, 〇: 0, 一: 1, 二: 2, 两: 2, 三: 3, 四: 4, 五: 5, 六: 6, 七: 7, 八: 8, 九: 9 }
const WEEKDAY_INDEX = { 一: 0, 二: 1, 三: 2, 四: 3, 五: 4, 六: 5, 日: 6, 天: 6 }

const PERIODS = {
  凌晨: { label: '凌晨', start: 0, end: 360 },
  早上: { label: '早上', start: 0, end: 720 },
  早晨: { label: '早上', start: 0, end: 720 },
  上午: { label: '上午', start: 0, end: 720 },
  中午: { label: '中午', start: 660, end: 840 },
  下午: { label: '下午', start: 720, end: 1080 },
  傍晚: { label: '傍晚', start: 1020, end: 1200 },
  晚上: { label: '晚上', start: 1080, end: 1440 },
  夜里: { label: '晚上', start: 1080, end: 1440 },
  夜间: { label: '晚上', start: 1080, end: 1440 },
  今晚: { label: '晚上', start: 1080, end: 1440 },
  明晚: { label: '晚上', start: 1080, end: 1440 },
  今早: { label: '早上', start: 0, end: 720 },
  明早: { label: '早上', start: 0, end: 720 },
}

const GREETING_REPLY =
  '你好！我是 AgenDo 的日程、待办和笔记助手。你可以直接问我「今天下午三点我有什么事情」，也可以告诉我要创建或修改什么；涉及修改时我会先请你确认。'
const THANKS_REPLY = '不客气，有需要随时找我。'
const BYE_REPLY = '再见，祝你今天顺利！'
const IDENTITY_REPLY =
  '我是 AgenDo 的智能助手，可以帮你查看和安排日程、待办、笔记，也能分析你上传的资料。你可以直接说「今天有什么安排」，或者告诉我要处理的事情。'

const MUTATION =
  /(?:创建|新建|添加|新增|加个|加一个|加一条|记录|记一下|记个|提醒我|设个|设置|取消|删掉|删除|移入|修改|改到|改成|更新|保存|生成|提交|整理|安排(?:一下|个|一个|到|在|明天|今天|后天|本周|这周|下周)|加到|加入|放到|插入)/
const AGENDA_WORD =
  /(?:日程|待办|任务|安排|事情|事项|什么事|啥事|有事|计划|行程|会议|开会|要做|要干|干嘛|做什么|有约|约了)/
const QUERY_WORD =
  /(?:有什么|有哪些|有没有|什么|啥|哪些|哪几|几点|几号|什么时候|查看|查一下|查查|看看|看一下|列一下|告诉我|吗|呢|干嘛|要干嘛|做什么|干啥)/
const ENDS_WITH_AGENDA = /(?:日程|待办|任务|安排|计划|行程)(?:表)?$/u

/** 纯问候、感谢、告别、自我介绍等不需要调用操作分析接口的浅层对话 */
export function smallTalkReply(text) {
  const plain = String(text ?? '')
    .trim()
    .replace(/[\s!！。.,，、~～?？]+/gu, '')
    .toLowerCase()
  if (!plain) return null
  if (
    /^(?:你好|您好|嗨|哈喽|hi|hello|hey|早上好|上午好|中午好|下午好|晚上好|早安|晚安|在吗|在不在)(?:呀|啊|哦|呢|吗|哈)?(?:agend[oa]|助手)?$/u.test(
      plain,
    )
  ) {
    return GREETING_REPLY
  }
  if (/^(?:谢谢|多谢|感谢|辛苦(?:了)?|thx|thanks|thankyou)(?:你|您)?(?:呀|啦|了)?$/u.test(plain)) {
    return THANKS_REPLY
  }
  if (/^(?:再见|拜拜|回头见|bye|goodbye)(?:啦|了)?$/u.test(plain)) return BYE_REPLY
  if (
    /^(?:你是谁|你叫什么(?:名字)?|你能做什么|你能帮我做什么|你会什么|你可以做什么|你都能做什么|怎么用你|怎么使用你)$/u.test(
      plain,
    ) ||
    /^(?:介绍|说说)(?:一下)?你自己$/u.test(plain)
  ) {
    return IDENTITY_REPLY
  }
  return null
}

function numberValue(token) {
  if (/^\d+$/u.test(token)) return Number(token)
  if (token.includes('十')) {
    const [tens, ones] = token.split('十')
    const left = tens ? (CN_DIGITS[tens] ?? 0) : 1
    const right = ones ? (CN_DIGITS[ones] ?? 0) : 0
    return left * 10 + right
  }
  let value = 0
  for (const char of token) value = value * 10 + (CN_DIGITS[char] ?? 0)
  return value
}

function clockLabel(minutes) {
  const hour = String(Math.floor(minutes / 60)).padStart(2, '0')
  const minute = String(minutes % 60).padStart(2, '0')
  return `${hour}:${minute}`
}

function validDate(year, month, day) {
  const date = new Date(year, month - 1, day)
  return date.getFullYear() === year && date.getMonth() === month - 1 && date.getDate() === day ? date : null
}

function singleDayRange(date, label) {
  const key = toDateKey(date)
  return { from: key, to: key, label: label ?? formatDateWithWeekday(key) }
}

function startOfWeek(date) {
  return addDays(date, -((date.getDay() + 6) % 7))
}

function parseDateRange(text, todayKey) {
  const base = parseDateKey(todayKey)
  const baseMonday = startOfWeek(base)

  const relativeDays = [
    [/大后天/u, 3, '大后天'],
    [/后天/u, 2, '后天'],
    [/明天|明日|明早|明晚/u, 1, '明天'],
    [/今天|今日|今儿|今早|今晚/u, 0, '今天'],
  ]
  for (const [pattern, offset, label] of relativeDays) {
    if (pattern.test(text)) return singleDayRange(addDays(base, offset), label)
  }

  if (/下(?:个)?(?:周|星期|礼拜)末/u.test(text)) {
    const saturday = addDays(baseMonday, 12)
    return { from: toDateKey(saturday), to: toDateKey(addDays(saturday, 1)), label: '下周末' }
  }
  if (/(?:本|这)?(?:个)?(?:周|星期|礼拜)末/u.test(text)) {
    const saturday = addDays(baseMonday, 5)
    return { from: toDateKey(saturday), to: toDateKey(addDays(saturday, 1)), label: '周末' }
  }

  const nextWeek = /下(?:个)?(?:周|星期|礼拜)/u.test(text)
  const thisWeek = /(?:本|这)(?:个)?(?:周|星期|礼拜)/u.test(text)
  const weekdayMatch = text.match(/(?:周|星期|礼拜)([一二三四五六日天])/u)
  if (nextWeek || thisWeek) {
    const monday = addDays(baseMonday, nextWeek ? 7 : 0)
    if (weekdayMatch) {
      return singleDayRange(addDays(monday, WEEKDAY_INDEX[weekdayMatch[1]]), `${nextWeek ? '下周' : '本周'}${weekdayMatch[1]}`)
    }
    return { from: toDateKey(monday), to: toDateKey(addDays(monday, 6)), label: nextWeek ? '下周' : '本周' }
  }
  if (weekdayMatch) {
    const dayIndex = WEEKDAY_INDEX[weekdayMatch[1]]
    const todayIndex = (base.getDay() + 6) % 7
    const daysAhead = (dayIndex - todayIndex + 7) % 7
    return singleDayRange(addDays(base, daysAhead), `周${weekdayMatch[1]}`)
  }

  const isoDate = text.match(/(20\d{2})\s*[-/.]\s*(\d{1,2})\s*[-/.]\s*(\d{1,2})/u)
  const fullDate = text.match(/(20\d{2})年\s*(\d{1,2})月\s*(\d{1,2})[日号]?/u)
  const monthDay = text.match(/(\d{1,2})月\s*(\d{1,2})[日号]/u)
  let year
  let month
  let day
  if (isoDate) {
    ;[year, month, day] = isoDate.slice(1).map(Number)
  } else if (fullDate) {
    ;[year, month, day] = fullDate.slice(1).map(Number)
  } else if (monthDay) {
    year = base.getFullYear()
    month = Number(monthDay[1])
    day = Number(monthDay[2])
  }
  if (year !== undefined) {
    let date = validDate(year, month, day)
    if (!date) return null
    if (!isoDate && !fullDate && toDateKey(date) < todayKey) date = validDate(year + 1, month, day)
    if (!date) return null
    return singleDayRange(date, formatDateWithWeekday(toDateKey(date)))
  }
  return null
}

function parseTime(text) {
  const periodMatch = text.match(/(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里|夜间|今晚|明晚|今早|明早)/u)
  const period = periodMatch ? PERIODS[periodMatch[1]] : null
  let hour = null
  let minute = 0
  let chineseClock = false

  const colonMatch = text.match(/(?:^|[^\d])(\d{1,2})[:：](\d{2})(?!\d)/u)
  if (colonMatch) {
    hour = Number(colonMatch[1])
    minute = Number(colonMatch[2])
  } else {
    const clockMatch = text.match(
      /(\d{1,2}|[零〇一二两三四五六七八九十]{1,3})\s*(?:点|时)(?:\s*(半|一刻|三刻|(\d{1,2}|[零〇一二两三四五六七八九十]{1,3})\s*分?))?/u,
    )
    if (clockMatch) {
      chineseClock = !/^\d+$/u.test(clockMatch[1])
      hour = numberValue(clockMatch[1])
      if (clockMatch[2] === '半') minute = 30
      else if (clockMatch[2] === '一刻') minute = 15
      else if (clockMatch[2] === '三刻') minute = 45
      else if (clockMatch[3]) minute = numberValue(clockMatch[3])
    }
  }

  if (hour !== null) {
    if (periodMatch) {
      if (periodMatch[1] === '凌晨') {
        if (hour === 12) hour = 0
      } else if (periodMatch[1] === '中午') {
        if (hour < 11) hour += 12
      } else if (!['早上', '早晨', '上午', '今早', '明早'].includes(periodMatch[1]) && hour < 12) {
        hour += 12
      }
    } else if (chineseClock && hour >= 1 && hour <= 5) {
      hour += 12
    }
    if (hour > 23 || minute > 59) hour = null
  }

  if (hour !== null) {
    const start = hour * 60 + minute
    return { start, end: start + 1, label: clockLabel(start), precise: true }
  }
  if (period) return { ...period, precise: false }
  return null
}

/** 解析“今天下午三点我有什么事情”这类日程/待办查询；不是查询则返回 null */
export function parseAgendaRequest(text, todayKey = TODAY_KEY) {
  const source = String(text ?? '').trim()
  if (!source || MUTATION.test(source)) return null
  if (!AGENDA_WORD.test(source)) return null
  const normalizedEnd = source.replace(/[?？!！。.\s]+$/u, '')
  const queryLike = QUERY_WORD.test(source)
  if (!queryLike && (/^(?:请|帮我|帮忙|麻烦|给我|替我|把|将)/u.test(source) || !ENDS_WITH_AGENDA.test(normalizedEnd))) {
    return null
  }

  const todoOnly =
    /(?:待办|任务|todo)/iu.test(source) &&
    !/(?:日程|安排|会议|开会|日历|行程|计划|事情|事项|要做|要干|干嘛|做什么|有约|约了)/u.test(source)
  const dateRange = parseDateRange(source, todayKey)
  const time = parseTime(source)
  if (!dateRange && !time) {
    return todoOnly
      ? { mode: 'todos', from: null, to: null, label: '全部', time: null }
      : { mode: 'agenda', from: todayKey, to: todayKey, label: '今天', time: null }
  }
  const range = dateRange ?? singleDayRange(parseDateKey(todayKey), '今天')
  return { mode: todoOnly ? 'todos' : 'agenda', ...range, time }
}

function minutesOf(isoValue) {
  const { hour, minute } = getBusinessClock(isoValue)
  return hour * 60 + minute
}

function eventAtTime(detail, time) {
  if (!detail) return false
  if (detail.is_all_day) return true
  if (!detail.start_at || !detail.end_at) return false
  const start = minutesOf(detail.start_at)
  const end = minutesOf(detail.end_at)
  return start < time.end && time.start < end
}

function todoAtTime(detail, time) {
  if (!detail?.deadline?.time || !detail.due_at) return false
  const minutes = minutesOf(detail.due_at)
  return minutes >= time.start && minutes < time.end
}

function sortedEvents(entries) {
  return entries
    .filter((entry) => entry.type === 'event')
    .sort((left, right) => (left.detail?.start_at || '').localeCompare(right.detail?.start_at || ''))
}

function sortedTodos(entries) {
  return entries
    .filter(
      (entry) =>
        entry.type === 'todo' &&
        entry.completion_status !== 'completed' &&
        entry.completion_status !== 'canceled',
    )
    .sort((left, right) =>
      (left.detail?.due_at || '9999').localeCompare(right.detail?.due_at || '9999'),
    )
}

function joinLimited(lines, limit = 8) {
  if (lines.length <= limit) return lines.join('\n')
  return `${lines.slice(0, limit).join('\n')}\n……等共 ${lines.length} 项`
}

function eventLine(entry, withDate = false) {
  const detail = entry.detail || {}
  let time = ''
  if (detail.is_all_day) time = '全天'
  else if (detail.start_at && detail.end_at) time = formatEventTimeRange(detail)
  const date = detail.start_at?.slice(0, 10)
  const prefix = withDate && date ? `${formatDateWithWeekday(date)} ` : ''
  return `- ${prefix}${time ? `${time} ` : ''}${entry.title}`
}

function todoLine(entry, todayKey, { withDate = false } = {}) {
  const detail = entry.detail || {}
  const due = detail.due_at || detail.deadline?.date || ''
  const dueDate = due.slice(0, 10)
  const time = formatTime(due)
  if (!dueDate) return `- 待办：${entry.title}`
  const dateLabel = withDate ? (dueDate === todayKey ? '今天' : formatDateCN(dueDate)) : ''
  const when = [dateLabel, time].filter(Boolean).join(' ')
  return `- 待办：${entry.title}${when ? `（${when} 截止）` : ''}`
}

function formatDay(entries, request, todayKey) {
  const events = sortedEvents(entries)
  const todos = sortedTodos(entries)
  if (!request.time) {
    const lines = [
      ...events.map((entry) => eventLine(entry)),
      ...todos.map((entry) => todoLine(entry, todayKey)),
    ]
    if (!lines.length) return `${request.label}没有日程安排，也没有到期的待办。`
    return `${request.label}的安排：\n${joinLimited(lines)}`
  }

  const time = request.time
  const atTimeEvents = events.filter((entry) => eventAtTime(entry.detail, time))
  const atTimeTodos = todos.filter((entry) => todoAtTime(entry.detail, time))
  const untimedTodos = todos.filter((entry) => !entry.detail?.deadline?.time)
  const otherEvents = events.filter((entry) => !atTimeEvents.includes(entry))
  const header = time.precise ? `${request.label} ${time.label}` : `${request.label}${time.label}`
  const primary = [
    ...atTimeEvents.map((entry) => eventLine(entry)),
    ...atTimeTodos.map((entry) => todoLine(entry, todayKey)),
  ]
  const parts = []
  parts.push(primary.length ? `${header} 你有以下安排：\n${joinLimited(primary)}` : `${header} 没有日程安排。`)
  if (untimedTodos.length) {
    parts.push(`${request.label}到期的待办：\n${joinLimited(untimedTodos.map((entry) => todoLine(entry, todayKey)))}`)
  }
  if (otherEvents.length) {
    parts.push(`${request.label}其他时段的安排：\n${joinLimited(otherEvents.map((entry) => eventLine(entry)))}`)
  }
  if (!primary.length && !untimedTodos.length && !otherEvents.length) return `${header} 没有安排。`
  return parts.join('\n')
}

function formatRange(entries, request, todayKey) {
  const events = sortedEvents(entries).filter(
    (entry) => !request.time || eventAtTime(entry.detail, request.time),
  )
  const todos = sortedTodos(entries).filter(
    (entry) => !request.time || !entry.detail?.deadline?.time || todoAtTime(entry.detail, request.time),
  )
  const items = [
    ...events.map((entry) => ({ key: entry.detail?.start_at || '', line: eventLine(entry, true) })),
    ...todos.map((entry) => ({
      key: entry.detail?.due_at || '9999',
      line: todoLine(entry, todayKey, { withDate: true }),
    })),
  ].sort((left, right) => left.key.localeCompare(right.key))
  const timeLabel = request.time ? (request.time.precise ? ' ' : '') + request.time.label : ''
  if (!items.length) {
    return request.time
      ? `${request.label}${timeLabel}没有安排。`
      : `${request.label}没有日程安排，也没有到期的待办。`
  }
  return `${request.label}${timeLabel}的安排：\n${joinLimited(items.map((item) => item.line))}`
}

function formatTodos(entries, request, todayKey) {
  const todos = sortedTodos(entries)
  if (!request.from) {
    if (!todos.length) return '目前没有未完成的待办。'
    return `目前有 ${todos.length} 项未完成的待办：\n${joinLimited(todos.map((entry) => todoLine(entry, todayKey, { withDate: true })))}`
  }
  const selected = request.time
    ? todos.filter((entry) => !entry.detail?.deadline?.time || todoAtTime(entry.detail, request.time))
    : todos
  if (!selected.length) return `${request.label}没有到期的待办。`
  const showDate = request.from !== request.to
  return `${request.label}到期的待办：\n${joinLimited(selected.map((entry) => todoLine(entry, todayKey, { withDate: showDate })))}`
}

/**
 * 本地自然对话兜底：问候类直接回答；日程/待办查询用当前账号数据回答。
 * 返回 null 表示不归这里处理，交给 /agent/analyze。
 */
export async function answerConversation(
  text,
  { todayKey = TODAY_KEY, loadCalendar, loadTodos } = {},
) {
  const smallTalk = smallTalkReply(text)
  if (smallTalk) return smallTalk
  const request = parseAgendaRequest(text, todayKey)
  if (!request) return null
  try {
    if (request.mode === 'todos' && !request.from) {
      if (!loadTodos) return null
      const data = await loadTodos({ include_completed: false })
      return formatTodos(data.entries ?? [], request, todayKey)
    }
    if (!loadCalendar) return null
    const data = await loadCalendar({
      from: request.from,
      to: request.to,
      include_completed: false,
    })
    const entries = data.entries ?? []
    if (request.mode === 'todos') return formatTodos(entries, request, todayKey)
    return request.from === request.to
      ? formatDay(entries, request, todayKey)
      : formatRange(entries, request, todayKey)
  } catch {
    return '我暂时没能读到你的日程数据，请稍后再试。'
  }
}
