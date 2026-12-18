import { defineStore } from 'pinia'
import { request } from '@/api/http'
import { useWorkspaceStore } from '@/stores/workspace'
import { useCalendarStore } from '@/stores/calendar'
import { formatDateCN, WEEKDAY_LABELS } from '@/utils/date'
import { listSessions, readSession, writeSession, updateSessionMeta, deleteSessionRecord } from './chatHistory'

const operationPath = (id) => '/operations/' + encodeURIComponent(id)
const PLAN_TEXT = '已生成执行计划，请核对后确认。'
const activeSessionKey = (account) => `agendo-active-session:${account}`
// 标签页级标记：本标签页是否已为当前账号生成过「入口对话」。
// 登录 / 新标签页 / 重开浏览器时无标记 → 新建一条空白对话；刷新时有标记 → 恢复上次会话，不丢输入
const ENTRY_SEEDED_KEY = 'agendo-ai-entry-seeded'
const newSessionId = () => 'sess_' + (typeof crypto !== 'undefined' && crypto.randomUUID ? crypto.randomUUID() : Date.now().toString(36))
// 会话切换 / 并发加载的竞态令牌：仅最后一次操作生效，避免乱序覆盖或重复建会话
let switchToken = 0
let loadHistoryPromise = null
// 新建会话完成后的短暂冷却：挡住「第一次已落库、第二次紧接着点」的快速连点产生重复空白会话
const NEW_SESSION_COOLDOWN_MS = 500
// AI 回答「思考阶段」的定时器：消息 id -> setTimeout 句柄
const thinkingTimers = new Map()
const clearThinkingTimers = () => {
  thinkingTimers.forEach((timer) => clearTimeout(timer))
  thinkingTimers.clear()
}
const actions = {
  TODO_CREATE: '创建待办', TODO_UPDATE: '更新待办', TODO_DELETE: '移入待办回收箱', TODO_SET_STATE: '变更待办状态',
  CALENDAR_CREATE: '创建日程', CALENDAR_UPDATE: '更新日程', CALENDAR_DELETE: '移入日程回收箱',
  NOTE_CREATE: '创建备忘', NOTE_UPDATE: '更新备忘', NOTE_DELETE: '移入备忘回收箱',
  ASSET_SAVE: '保存文件', ASSET_UPDATE: '更新文件', RELATION_CREATE: '建立关联', RELATION_DELETE: '解除关联',
}

const stepLabels = {
  PENDING: '待执行', RUNNING: '执行中', SUCCEEDED: '已完成',
  FAILED: '失败', UNKNOWN: '结果待核实', SKIPPED: '未执行',
}
const fieldLabels = {
  title: '标题', description: '说明', deadline: '截止', priority: '优先级', reminder: '提醒',
  date: '日期', startTime: '开始时间', endTime: '结束时间', location: '地点',
  allDay: '全天', recurrence: '重复', body: '正文', status: '状态', action: '状态操作',
  displayName: '文件名称', purpose: '用途', keywords: '关键词', inLibrary: '加入资料库', scope: '修改范围',
  changes: '变更内容', id: '目标编号', seriesId: '系列编号', occurrenceNo: '实例序号', revision: '目标版本',
  uploadId: '上传文件编号', left: '关联一端', right: '关联另一端',
}
const labelToKey = Object.fromEntries(Object.entries(fieldLabels).map(([key, label]) => [label, key]))
const scopeLabels = { THIS: '仅本次', THIS_AND_FOLLOWING: '本次及以后', ENTIRE_SERIES: '整个系列' }
const priorityLabels = { NORMAL: '常规', IMPORTANT: '重要', URGENT: '紧急', DEFERABLE: '可延后' }
const actionLabels = { COMPLETE: '完成', CANCEL: '取消', REOPEN: '重开' }
const recurrenceLabels = { DAILY: '每天', WEEKLY: '每周', MONTHLY: '每月' }
// 识别被字符串化的 JSON（模型偶尔把对象字段输出成字符串），统一转成自然语言
const parseJsonLike = (value) => {
  if (typeof value !== 'string') return { parsed: false }
  const text = value.trim()
  if (!text || (text[0] !== '{' && text[0] !== '[')) return { parsed: false }
  try { return { parsed: true, value: JSON.parse(text) } } catch { return { parsed: false } }
}
// 把结构化字段值翻译成自然语言，避免在核对/执行详情里暴露原始 JSON
export function formatValue(key, value) {
  if (value === null || value === undefined) return key === 'recurrence' ? '不重复' : '无'
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (typeof value === 'string') {
    const parsed = parseJsonLike(value)
    if (parsed.parsed) return formatValue(key, parsed.value)
  }
  if (key === 'recurrence') return formatRecurrence(value)
  if (typeof value === 'object') {
    if (key === 'deadline') {
      const date = value.date ? formatDateCN(value.date) : ''
      const time = value.type === 'DATETIME' && value.time ? ` ${value.time}` : ''
      return date + time || '无'
    }
    if (key === 'reminder') return formatReminder(value)
    return Object.entries(value).map(([k, v]) => `${fieldLabels[k] || k}：${formatValue(k, v)}`).join('；')
  }
  if (key === 'priority') return priorityLabels[value] || String(value)
  if (key === 'scope') return scopeLabels[value] || String(value)
  if (key === 'action') return actionLabels[value] || String(value)
  return String(value)
}
function formatReminder(value) {
  if (value.type === 'NONE' || value.mode === 'DISABLED') return '不提醒'
  if (value.type === 'BEFORE_MINUTES') return `提前${value.value ?? ''}分钟`
  if (value.type === 'AT_TIME') return value.time ? `定时提醒 ${value.time}` : '准时提醒'
  if (value.mode === 'ENABLED') return '已开启提醒'
  return Object.entries(value).map(([k, v]) => `${fieldLabels[k] || k}：${formatValue(k, v)}`).join('；')
}
function formatRecurrence(value) {
  if (!value) return '不重复'
  if (typeof value === 'string') return recurrenceLabels[value] || '无'
  if (typeof value !== 'object') return '无'
  const base = recurrenceLabels[value.type]
  if (!base) return Object.entries(value).map(([k, v]) => `${fieldLabels[k] || k}：${formatValue(k, v)}`).join('；')
  if (value.type === 'WEEKLY' && Array.isArray(value.weekdays) && value.weekdays.length) {
    const names = value.weekdays.map((n) => WEEKDAY_LABELS[(Number(n) - 1) % 7] || n).join('、')
    return `每周 ${names}`
  }
  if (value.type === 'MONTHLY' && value.dayOfMonth) return `每月${value.dayOfMonth}日`
  return base
}
// 候选字段可能是字符串化的 JSON（kind==='json'），统一翻译成自然语言，兼容历史快照里未带 display 的字段
export function formatFieldValue(field) {
  return formatValue(field.key, field.value)
}
// 执行计划详情里的字段值兜底翻译：旧版历史快照可能已把 JSON 字符串存进 before/after，按中文标签反查字段名后重新格式化
export function formatDisplayText(label, text) {
  if (text === null || text === undefined) return ''
  if (typeof text === 'string') {
    const parsed = parseJsonLike(text)
    if (!parsed.parsed) return text
    return formatValue(labelToKey[label] || label, parsed.value)
  }
  return formatValue(labelToKey[label] || label, text)
}
const objectPaths = { TODO: '/todos/', CALENDAR: '/calendar/events/', NOTE: '/notes/', ASSET: '/assets/' }

async function describeSteps(steps) {
  return Promise.all(steps.map(async (step) => {
    const { changes, ...args } = step.args
    delete args.revision
    const fields = changes || args
    let before
    const type = step.action.split('_')[0]
    const path = typeof args.seriesId === 'string' && args.occurrenceNo
      ? '/calendar/series/' + encodeURIComponent(args.seriesId) + '/occurrences/' + encodeURIComponent(args.occurrenceNo)
      : objectPaths[type] && typeof args.id === 'string' ? objectPaths[type] + encodeURIComponent(args.id) : null
    if (path) {
      try { before = await request(path) } catch (error) {
        if (error.status === 401) throw error
      }
    }
    const lines = Object.entries(fields).map(([key, value]) => ({
      label: fieldLabels[key] || key, before: before && key in before ? formatValue(key, before[key]) : null, after: formatValue(key, value),
    }))
    if (changes && args.scope) lines.unshift({ label: '修改范围', before: null, after: formatValue('scope', args.scope) })
    return { stepId: step.stepId, action: step.action, target: before?.title || before?.displayName, lines }
  }))
}
const stepFor = candidate => ({
  stepId: candidate.stepId, action: candidate.action,
  args: Object.fromEntries(candidate.fields.map(field => [field.key, field.kind === 'json' ? JSON.parse(field.value) : field.value])),
  dependsOn: Array.from(candidate.dependsOn || []),
})
function prepareCandidates(source) {
  const candidates = source.filter(candidate => Object.hasOwn(actions, candidate.action))
  const ids = new Map(candidates.map((candidate, index) => [candidate.clientId, 's' + (index + 1)]))
  return candidates.map((candidate, index) => {
    const fields = Object.entries(candidate.draft || {}).map(([key, value]) => ({
      key, label: fieldLabels[key] || key,
      kind: typeof value === 'boolean' ? 'boolean' : typeof value === 'string' && !parseJsonLike(value).parsed ? 'text' : 'json',
      value: typeof value === 'string' || typeof value === 'boolean' ? value : JSON.stringify(value),
    }))
    return {
      stepId: 's' + (index + 1), action: candidate.action, label: actions[candidate.action], selected: true,
      source: candidate.source, fields,
      dependsOn: (candidate.dependsOn || []).map(id => ids.get(id) || id),
    }
  })
}
function taskData(operation, plan) {
  const snapshot = plan.snapshot
  const verified = snapshot?.planVersion === operation.planVersion && snapshot.fingerprint === operation.fingerprint
  const steps = operation.steps.map((step) => {
    const details = verified ? snapshot.description.find(item => item.stepId === step.stepId) : null
    return {
      id: step.stepId, operation: actions[details?.action] ?? step.stepId,
      status: step.status, statusLabel: operation.phase === 'READY' ? '待你确认' : stepLabels[step.status],
      reason: step.reason, evidence: step.evidence,
      summary: step.reason, output: step.output, details,
    }
  })
  return {
    task: { id: operation.id, instruction: plan.instruction },
    operation, steps, verified,
    canRetry: (operation.phase === 'FINISHED' && steps.some(step => ['FAILED', 'SKIPPED'].includes(step.status)))
      || operation.phase === 'RECONCILING',
  }
}

export const useAiStore = defineStore('ai', {
  state: () => ({
    messages: [], pending: [], queued: [], thinking: false, draft: '',
    task: null, taskLoading: false, currentPlan: null, seq: 0, interactionId: null,
    attachment: null, input: null, clarificationPrompt: '', questions: [],
    historyAccount: null, candidates: [], editingCandidates: false, previewIntent: null,
    undoDraft: null, taskError: '', pollVersion: 0,
    historyViewId: null,
    sessions: [], activeSessionId: null,
    // 新建会话的进行中标志与冷却截止时间：随 store 实例隔离，避免跨调用泄漏
    _newSessionRunning: false, _newSessionCooldownUntil: 0,
  }),

  getters: { pendingCount: (state) => state.pending.length },

  actions: {
    async loadHistory() {
      const account = useWorkspaceStore().user?.id
      if (!account) return
      // 合并并发调用：防止短时间内多次触发重复创建空白会话
      if (loadHistoryPromise) return loadHistoryPromise
      loadHistoryPromise = this._loadHistory(account)
      try {
        return await loadHistoryPromise
      } finally {
        loadHistoryPromise = null
      }
    },

    async _loadHistory(account) {
      // 账号已加载且当前会话已就绪时跳过，避免覆盖内存中正在进行的对话
      if (this.historyAccount === account && this.activeSessionId) return
      if (this.historyAccount) { clearThinkingTimers(); this.pollVersion += 1; this.$reset() }
      this.historyAccount = account
      if (!globalThis.indexedDB) return
      try {
        let list = await listSessions(account)
        if (!list.length) {
          const now = Date.now()
          const meta = await writeSession(account, {
            id: newSessionId(), title: '新对话', createdAt: now, updatedAt: now, messages: [], plan: null,
          })
          list = [meta]
        }
        this.sessions = list
        const seeded = globalThis.sessionStorage?.getItem(ENTRY_SEEDED_KEY)
        if (!seeded) {
          // 先找已有的空白「新对话」（标题为「新对话」且从未发送过用户消息），有则直接复用，避免重复创建
          let reusable = null
          for (const s of list) {
            if (s.title !== '新对话') continue
            const data = await readSession(s.id)
            const hasUser = (data?.messages || []).some((m) => m.role === 'user')
            if (!hasUser) { reusable = s; break }
          }
          globalThis.sessionStorage?.setItem(ENTRY_SEEDED_KEY, '1')
          if (reusable) {
            await this.switchSession(reusable.id)
          } else {
            const now = Date.now()
            const meta = await writeSession(account, {
              id: newSessionId(), title: '新对话', createdAt: now, updatedAt: now, messages: [], plan: null,
            })
            this.sessions = [meta, ...list]
            await this.switchSession(meta.id)
          }
        } else {
          // 刷新页面：恢复上次活跃会话，不打断正在进行的对话
          const saved = localStorage.getItem(activeSessionKey(account))
          const target = list.some((s) => s.id === saved) ? saved : list[0].id
          await this.switchSession(target)
        }
      } catch {
        useWorkspaceStore().showToast('此浏览器无法读取助手历史')
      }
    },

    /** 登录成功后调用：清除入口标记，保证进入应用时新建一条空白对话 */
    onLogin() {
      globalThis.sessionStorage?.removeItem(ENTRY_SEEDED_KEY)
    },

    /** 登出时调用：清除入口标记并停止运行态，保证下次登录重新生成入口对话 */
    onLogout() {
      globalThis.sessionStorage?.removeItem(ENTRY_SEEDED_KEY)
      clearThinkingTimers()
      this.pollVersion += 1
    },

    pushMessage(role, text, extra) {
      const message = { id: ++this.seq, role, text, at: Date.now(), ...extra }
      if (role === 'ai') {
        // instant 为即时反馈（如选文件、错误提示），跳过思考与打字直接全文显示
        const instant = Boolean(extra?.instant)
        delete message.instant
        message.streaming = !instant
        message.thinking = !instant
        if (message.thinking) {
          const full = text?.length ?? 0
          // 思考时长随回答长度自适应，700ms ~ 1800ms，模拟模型推理耗时
          const delay = Math.min(1800, Math.max(700, 700 + full * 8))
          thinkingTimers.set(message.id, setTimeout(() => this.beginStreaming(message.id), delay))
        }
      }
      this.messages.push(message)
      this.persistChat()
    },

    /** 思考阶段结束，转入逐字输出阶段 */
    beginStreaming(id) {
      thinkingTimers.delete(id)
      const idx = this.messages.findIndex(message => message.id === id)
      if (idx < 0 || !this.messages[idx].thinking) return
      this.messages[idx] = { ...this.messages[idx], thinking: false }
      this.messages = [...this.messages]
      this.persistChat()
    },

    /** 序列化对话历史时剥离运行时的播放标记，避免下次加载历史时重播思考/打字效果 */
    persistChat() {
      const account = this.historyAccount || useWorkspaceStore().user?.id
      if (!account || !this.activeSessionId || !globalThis.indexedDB) return
      const messages = this.messages.map(({ streaming: _streaming, thinking: _thinking, ...rest }) => rest)
      const idx = this.sessions.findIndex((s) => s.id === this.activeSessionId)
      const current = idx >= 0 ? this.sessions[idx] : null
      // 会话标题取自首条用户消息（与 DeepSeek 一致），用户手动重命名后不再覆盖
      const firstUser = this.messages.find((m) => m.role === 'user')
      const derived = String(firstUser?.text || '').replace(/\s+/g, ' ').trim().slice(0, 24)
      const title = current?.title && current.title !== '新对话' ? current.title : (derived || '新对话')
      const updatedAt = Date.now()
      if (idx >= 0) {
        this.sessions[idx] = { ...current, title, updatedAt }
        this.sessions = [...this.sessions].sort((a, b) => b.updatedAt - a.updatedAt)
      }
      void writeSession(account, {
        id: this.activeSessionId,
        title,
        createdAt: current?.createdAt ?? updatedAt,
        updatedAt,
        messages,
        plan: this.currentPlan,
        questions: this.questions,
      }).catch(() => {
        useWorkspaceStore().showToast('此浏览器无法保存助手历史')
      })
    },

    /** 切换到指定会话：停掉当前运行态，加载目标会话的消息快照 */
    async switchSession(id) {
      if (!id || id === this.activeSessionId) return
      const account = useWorkspaceStore().user?.id
      // 竞态令牌：快速连点多条会话时，仅最后一次读取结果生效，防止旧会话快照覆盖新会话
      const token = ++switchToken
      clearThinkingTimers()
      this.pollVersion += 1
      this.thinking = false
      this.taskLoading = false
      try {
        const data = (await readSession(id)) || { messages: [], plan: null }
        if (token !== switchToken) return
        this.messages = data.messages || []
        this.seq = this.messages.at(-1)?.id ?? 0
        // 非当前编辑态的会话一律按快照展示：剥离 plan.id，避免被当作实时计划渲染空面板
        this.currentPlan = data.plan?.instruction ? { instruction: data.plan.instruction } : { instruction: '' }
        this.task = { task: this.currentPlan, steps: [], operation: null }
        this.candidates = []
        this.editingCandidates = false
        this.historyViewId = null
        this.clarificationPrompt = ''
        this.questions = Array.isArray(data.questions) ? data.questions : []
        this.input = null
        this.interactionId = null
        this.attachment = null
        this.draft = ''
        this.taskError = ''
        this.undoDraft = null
        this.previewIntent = null
        this.activeSessionId = id
        if (account) localStorage.setItem(activeSessionKey(account), id)
      } catch {
        useWorkspaceStore().showToast('切换对话失败，请重试')
      }
    },

    /** 新建一条空白会话并切换过去 */
    async newSession() {
      // 防止快速连点产生多条空白会话：进行中拦截 + 完成后短暂冷却
      if (this._newSessionRunning || Date.now() < this._newSessionCooldownUntil) return
      this._newSessionRunning = true
      this._newSessionCooldownUntil = Date.now() + NEW_SESSION_COOLDOWN_MS
      try {
        return await this._newSession()
      } finally {
        this._newSessionRunning = false
      }
    },

    async _newSession() {
      const account = useWorkspaceStore().user?.id
      if (!account) return
      this.persistChat()
      clearThinkingTimers()
      this.pollVersion += 1
      this.thinking = false
      const now = Date.now()
      try {
        const meta = await writeSession(account, {
          id: newSessionId(), title: '新对话', createdAt: now, updatedAt: now, messages: [], plan: null,
        })
        this.sessions = [meta, ...this.sessions]
        await this.switchSession(meta.id)
      } catch {
        useWorkspaceStore().showToast('新建对话失败，请重试')
      }
    },

    /** 删除一条会话；若删除的是当前会话则自动切到下一条 */
    async deleteSession(id) {
      const account = useWorkspaceStore().user?.id
      if (!account || !id) return
      try {
        await deleteSessionRecord(id)
      } catch {
        useWorkspaceStore().showToast('删除对话失败，请重试')
        return
      }
      this.sessions = this.sessions.filter((s) => s.id !== id)
      if (this.activeSessionId === id) {
        // 先解绑当前会话，避免后续 newSession 内的 persistChat 把刚删除的会话写回库（死回复活）
        this.activeSessionId = null
        if (this.sessions.length) await this.switchSession(this.sessions[0].id)
        else await this.newSession()
      }
    },

    /** 重命名会话标题 */
    async renameSession(id, title) {
      const account = useWorkspaceStore().user?.id
      const text = String(title || '').trim()
      if (!account || !id || !text) return
      try {
        await updateSessionMeta(id, { title: text, updatedAt: Date.now() })
      } catch {
        useWorkspaceStore().showToast('重命名失败，请重试')
        return
      }
      const idx = this.sessions.findIndex((s) => s.id === id)
      if (idx >= 0) {
        this.sessions[idx] = { ...this.sessions[idx], title: text, updatedAt: Date.now() }
        this.sessions = [...this.sessions].sort((a, b) => b.updatedAt - a.updatedAt)
      }
    },

    /** 组件播放完打字效果后调用，清除流式标记，避免组件重挂载时重播已看过的回答 */
    markStreamed(id) {
      thinkingTimers.delete(id)
      const idx = this.messages.findIndex(message => message.id === id)
      if (idx < 0 || !this.messages[idx].streaming) return
      this.messages[idx] = { ...this.messages[idx], streaming: false, thinking: false }
      this.messages = [...this.messages]
      this.persistChat()
    },

    pickAttachment() {
      const input = document.createElement('input')
      input.type = 'file'
      input.accept = '.pdf,.docx,.png,.jpg,.jpeg'
      input.onchange = () => {
        this.attachment = input.files?.[0] ?? null
        if (this.attachment) this.pushMessage('ai', '已选择文件：' + this.attachment.name, { instant: true })
      }
      input.click()
    },

    async send(raw) {
      if (!this.activeSessionId) await this.loadHistory()
      const text = (raw ?? this.draft).trim()
      if ((!text && !this.attachment) || this.thinking) return
      const prompt = text || '请分析所选文件'
      const accountId = useWorkspaceStore().user?.id
      this.pushMessage('user', prompt)
      this.draft = ''
      this.thinking = true
      try {
        this.interactionId ??= crypto.randomUUID()
        const fullPrompt = this.clarificationPrompt ? this.clarificationPrompt + '\n补充：' + prompt : prompt
        const body = { interactionId: this.interactionId, prompt: fullPrompt }
        if (this.attachment) {
          const upload = new FormData()
          upload.set('file', this.attachment)
          upload.set('interactionId', this.interactionId)
          const staged = await request('/uploads', { method: 'POST', body: upload })
          this.input = { type: 'UPLOAD', uploadId: staged.id }
          this.attachment = null
        }
        if (this.input) body.input = this.input
        const analysis = await request('/agent/analyze', { method: 'POST', body })
        if (useWorkspaceStore().user?.id !== accountId) return
        if (analysis.kind === 'CLARIFICATION') {
          this.clarificationPrompt = fullPrompt
          this.questions = analysis.questions ?? []
          this.pushMessage('ai', analysis.questions?.map((question) => question.text).join('\n') || '请补充具体要求。')
          return
        }
        this.interactionId = null
        this.clarificationPrompt = ''
        this.questions = []
        this.input = null
        if (analysis.kind === 'ANSWER') {
          this.pushMessage('ai', analysis.analysisText || analysis.message || '已收到。')
          return
        }
        const candidates = prepareCandidates(analysis.candidates ?? [])
        if (analysis.kind === 'NO_ACTION' || !candidates.length) {
          this.pushMessage('ai', analysis.kind === 'NO_ACTION'
            ? analysis.message || '没有识别到可执行的操作，可以换一种说法再试。'
            : '没有可执行的候选操作。')
          return
        }
        this.candidates = candidates
        this.currentPlan = { instruction: fullPrompt }
        this.task = { task: this.currentPlan, steps: [], operation: null }
        this.editingCandidates = true
        this.previewIntent = null
        this.undoDraft = null
        this.taskError = ''
        this.pushMessage('ai', '已整理候选操作，可逐项核对后预览。', {
          detail: { kind: 'candidates', candidates: JSON.parse(JSON.stringify(this.candidates)) },
        })
      } catch (error) {
        if (useWorkspaceStore().user?.id === accountId) this.pushMessage('ai', error.message, { instant: true })
      } finally {
        if (useWorkspaceStore().user?.id === accountId) this.thinking = false
      }
    },

    runQuickAction(key) {
      if (key === 'analyze') {
        this.pickAttachment()
        return
      }
      this.draft = { todo: '请把以下内容整理为待办：', schedule: '请根据以下内容创建日程：', note: '请根据以下内容创建备忘：' }[key] || ''
    },

    async previewPlan() {
      const plan = this.currentPlan
      const operation = this.task?.operation
      if (!this.candidates.length || this.taskLoading) return
      await this.withTaskRequest(async () => {
        const selected = this.candidates.filter(candidate => candidate.selected)
        if (!selected.length) throw new Error('请至少选择一项要预览的操作')
        const steps = selected.map(candidate => {
          try { return stepFor(candidate) } catch { throw new Error('请检查「' + candidate.label + '」中的结构化内容') }
        })
        const ids = new Set(steps.map(step => step.stepId))
        if (steps.some(step => step.dependsOn.some(id => !ids.has(id)))) throw new Error('请一并选择所需的前置操作')
        const description = await describeSteps(steps)
        const body = { steps }
        if (operation && !['DRAFT', 'READY'].includes(operation.phase)) throw new Error('这个计划已开始处理，请重新分析')
        const signature = JSON.stringify(body)
        if (this.previewIntent?.signature !== signature) this.previewIntent = { signature, key: crypto.randomUUID() }
        const result = operation
          ? await request(operationPath(operation.id) + '/plan', { method: 'PUT', body: { ...body, revision: operation.revision } })
          : await request('/operations', { method: 'POST', body, headers: { 'Idempotency-Key': this.previewIntent.key } })
        if (this.currentPlan !== plan) return
        this.currentPlan = {
          id: result.id, instruction: plan.instruction,
          snapshot: { planVersion: result.planVersion, fingerprint: result.fingerprint, description, steps },
          candidates: JSON.parse(JSON.stringify(this.candidates)),
        }
        this.task = taskData(result, this.currentPlan)
        this.editingCandidates = false
        // 预览成功后把最终编辑过的候选写回历史，刷新回看时展示的是确认版而非初始版
        this.syncCandidatesToHistory()
        this.previewIntent = null
        // 同一计划反复修订预览时，复用已有消息就地更新详情，避免产生重复的实时计划卡片
        this.setPlanMessageDetail(result.id, {
          planId: result.id,
          steps: JSON.parse(JSON.stringify(this.task.steps)),
          verified: Boolean(this.task.verified),
        })
      })
    },

    async openTask(planId) {
      // 传入 planId 时按编号读取历史计划；否则读取当前计划
      const viewingHistory = Boolean(planId && planId !== this.currentPlan?.id)
      const plan = viewingHistory ? { id: planId } : this.currentPlan
      // 没有可加载的计划时：打开一个空工作台让用户发起新对话，避免入口在新用户/未生成计划时完全失效
      if (!plan?.id) {
        if (!this.currentPlan) this.currentPlan = { instruction: '' }
        this.historyViewId = null
        if (!this.task) {
          this.task = { task: this.currentPlan, steps: [], operation: null }
        }
        return
      }
      if (viewingHistory) this.historyViewId = planId
      else this.historyViewId = null
      this.task = viewingHistory || !(this.task?.operation?.id === plan.id)
        ? { task: plan, steps: [], operation: null }
        : this.task
      await this.withTaskRequest(async () => {
        const result = await request(operationPath(plan.id))
        // 历史计划用接口返回构造只读视图；当前计划需保持 currentPlan 引用以匹配守卫
        const viewPlan = viewingHistory
          ? { id: plan.id, instruction: result.instruction || this.currentPlan?.instruction || '' }
          : this.currentPlan
        this.task = taskData(result, viewPlan)
      })
      // 仅对当前计划补全旧版对话里缺失的详情快照
      if (!viewingHistory) {
        const lastPlan = [...this.messages].reverse()
          .find(m => m.role === 'ai' && m.text === PLAN_TEXT)
        if (lastPlan && !lastPlan.detail && this.task?.steps?.length) {
          lastPlan.detail = {
            planId: plan.id,
            steps: JSON.parse(JSON.stringify(this.task.steps)),
            verified: Boolean(this.task.verified),
          }
        }
      }
    },

    /** 把当前候选的最新快照回写到最后一条候选消息详情并落库，保证回看历史时能展开当时的候选操作 */
    syncCandidatesToHistory() {
      let idx = -1
      for (let i = this.messages.length - 1; i >= 0; i -= 1) {
        if (this.messages[i].role === 'ai' && this.messages[i].detail?.kind === 'candidates') { idx = i; break }
      }
      if (idx < 0 || !this.candidates?.length) return
      const prev = this.messages[idx].detail || {}
      this.messages[idx] = {
        ...this.messages[idx],
        detail: { ...prev, kind: 'candidates', candidates: JSON.parse(JSON.stringify(this.candidates)) },
      }
      this.messages = [...this.messages]
      this.persistChat()
    },

    /** 把当前计划的最新步骤快照回写到对应历史消息详情并落库，保证回看历史看到的是最终结果而非预览时的冻结状态 */
    syncPlanDetailToHistory(planId = this.currentPlan?.id) {
      if (!planId || this.currentPlan?.id !== planId || !this.task?.steps?.length) return
      const idx = this.messages.findIndex(m => m.role === 'ai' && m.detail?.planId === planId)
      if (idx < 0) return
      this.messages[idx] = {
        ...this.messages[idx],
        detail: {
          planId,
          steps: JSON.parse(JSON.stringify(this.task.steps)),
          verified: Boolean(this.task.verified),
        },
      }
      this.messages = [...this.messages]
      this.persistChat()
    },

    /** 同一计划编号的预览消息只保留一条：已存在则就地更新详情，否则新增 */
    setPlanMessageDetail(planId, detail) {
      const idx = this.messages.findIndex(m => m.role === 'ai' && m.detail?.planId === planId)
      if (idx >= 0) {
        this.messages[idx] = { ...this.messages[idx], text: PLAN_TEXT, detail }
        this.messages = [...this.messages]
      } else {
        this.pushMessage('ai', PLAN_TEXT, { detail })
        return
      }
      this.persistChat()
    },

    /** 从历史计划视图返回当前任务 */
    returnToCurrent() {
      this.historyViewId = null
      if (this.currentPlan?.id) this.openTask()
      else this.task = null
    },

    editPlan() {
      const plan = this.currentPlan
      if (!plan) return
      const candidates = plan.candidates || []
      this.candidates = candidates[0]?.fields ? JSON.parse(JSON.stringify(candidates)) : prepareCandidates(candidates)
      if (!this.candidates.length) {
        this.taskError = '此计划缺少可核对的草稿，请重新发送指令。'
        return
      }
      this.editingCandidates = true
    },

    closeTask() {
      this.task = null
      this.undoDraft = null
    },

    async withTaskRequest(action) {
      if (this.taskLoading) return
      this.taskLoading = true
      this.taskError = ''
      try { await action() } catch (error) {
        this.taskError = error.message
      } finally { this.taskLoading = false }
    },

    async refreshOperation(plan = this.currentPlan) {
      const result = await request(operationPath(plan.id))
      if (this.currentPlan === plan && this.task) {
        this.task = taskData(result, plan)
        // 执行结束后把最终步骤状态回写历史，避免回看时只停留在预览时刻的待确认状态
        if (result.phase === 'FINISHED') this.syncPlanDetailToHistory(plan.id)
      }
      return result
    },

    async watchOperation(plan) {
      const account = useWorkspaceStore().user?.id
      const run = ++this.pollVersion
      try {
        for (let attempt = 0; attempt < 24; attempt += 1) {
          if (this.pollVersion !== run || this.currentPlan !== plan || useWorkspaceStore().user?.id !== account) return
          const result = await this.refreshOperation(plan)
          if (result.phase === 'FINISHED') {
            await Promise.all([useWorkspaceStore().bootstrap(), useCalendarStore().refreshAfterMutation()])
            return
          }
          await new Promise(resolve => setTimeout(resolve, 500))
        }
      } catch (error) {
        if (this.pollVersion === run && this.currentPlan === plan) this.taskError = error.message
      }
    },

    async confirmPlan() {
      const operation = this.task?.operation
      if (operation?.phase !== 'READY' || !this.task.verified || this.editingCandidates) return
      const { id, revision, planVersion, fingerprint } = operation
      await this.withTaskRequest(async () => {
        await request(operationPath(id) + '/confirm', { method: 'POST', body: { revision, planVersion, fingerprint } })
        void this.watchOperation(this.currentPlan)
      })
    },

    async stopPlan() {
      const operation = this.task?.operation
      if (!operation || !['READY', 'RUNNING', 'RECONCILING'].includes(operation.phase)) return
      await this.withTaskRequest(async () => {
        await request(operationPath(operation.id) + '/stop', { method: 'POST', body: { revision: operation.revision } })
        void this.watchOperation(this.currentPlan)
      })
    },

    async retryPlan() {
      const operation = this.task?.operation
      if (!operation || !this.task.canRetry) return
      await this.withTaskRequest(async () => {
        try {
          await request(operationPath(operation.id) + '/retry', {
            method: 'POST', body: { revision: operation.revision, planVersion: operation.planVersion },
          })
        } catch (error) {
          await this.refreshOperation()
          if (error.code !== 'RESULT_PENDING') throw error
          this.taskError = '部分步骤结果仍待核实。'
        }
        void this.watchOperation(this.currentPlan)
      })
    },

    async previewUndo() {
      const operation = this.task?.operation
      if (!operation?.undoAvailable) return
      await this.withTaskRequest(async () => {
        const result = await request(operationPath(operation.id) + '/undo-preview', {
          method: 'POST', body: { revision: operation.revision },
        })
        this.undoDraft = result
        await this.refreshOperation()
      })
    },

    async confirmUndo() {
      if (!this.undoDraft?.steps.length) return
      const { revision, undoBatchId, fingerprint } = this.undoDraft
      const id = this.task.operation.id
      await this.withTaskRequest(async () => {
        try {
          await request(operationPath(id) + '/undo-confirm', { method: 'POST', body: { revision, undoBatchId, fingerprint } })
        } catch (error) {
          this.undoDraft = null
          await this.refreshOperation()
          throw error
        }
        this.undoDraft = null
        const latest = await this.refreshOperation()
        this.taskError = latest.undoAvailable ? '已处理此次撤销，请重新查看剩余可撤销范围。' : '撤销已处理，请查看相关条目。'
        await Promise.all([useWorkspaceStore().bootstrap(), useCalendarStore().refreshAfterMutation()])
      })
    },

    confirmPending() {},
  },
})
