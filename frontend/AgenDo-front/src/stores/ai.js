import { defineStore } from 'pinia'
import { getCalendar, getTodos } from '@/api'
import { request } from '@/api/http'
import { useWorkspaceStore } from '@/stores/workspace'
import { useCalendarStore } from '@/stores/calendar'
import { answerConversation } from '@/utils/conversation'
import { readChat, writeChat } from './chatHistory'

const operationPath = (id) => '/operations/' + encodeURIComponent(id)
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
  id: '目标编号', seriesId: '系列编号', occurrenceNo: '实例序号', revision: '目标版本',
  uploadId: '上传文件编号', left: '关联一端', right: '关联另一端',
}
const scopeLabels = { THIS: '仅本次', THIS_AND_FOLLOWING: '本次及以后', ENTIRE_SERIES: '整个系列' }
const valueLabel = value => {
  if (value === null || value === undefined) return '无'
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (typeof value === 'object') return JSON.stringify(value)
  return scopeLabels[value] || String(value)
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
      label: fieldLabels[key] || key, before: before && key in before ? valueLabel(before[key]) : null, after: valueLabel(value),
    }))
    if (changes && args.scope) lines.unshift({ label: '修改范围', before: null, after: valueLabel(args.scope) })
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
      kind: typeof value === 'boolean' ? 'boolean' : typeof value === 'string' ? 'text' : 'json',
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
  }),

  getters: { pendingCount: (state) => state.pending.length },

  actions: {
    async loadHistory() {
      const account = useWorkspaceStore().user?.id
      if (!account || this.historyAccount === account) return
      if (this.historyAccount) this.$reset()
      this.historyAccount = account
      if (!globalThis.indexedDB) return
      try {
        const history = await readChat(account)
        if (this.historyAccount !== account || !history || this.messages.length) return
        this.messages = history.messages
        this.seq = this.messages.at(-1)?.id ?? 0
        this.currentPlan = history.plan
      } catch {
        useWorkspaceStore().showToast('此浏览器无法读取助手历史')
      }
    },

    pushMessage(role, text, extra) {
      this.messages.push({ id: ++this.seq, role, text, at: Date.now(), ...extra })
      if (this.historyAccount && globalThis.indexedDB) {
        const history = JSON.parse(JSON.stringify({ messages: this.messages, plan: this.currentPlan }))
        void writeChat(this.historyAccount, history).catch(() => {
          useWorkspaceStore().showToast('此浏览器无法保存助手历史')
        })
      }
    },

    pickAttachment() {
      const input = document.createElement('input')
      input.type = 'file'
      input.accept = '.pdf,.docx,.png,.jpg,.jpeg'
      input.onchange = () => {
        this.attachment = input.files?.[0] ?? null
        if (this.attachment) this.pushMessage('ai', '已选择文件：' + this.attachment.name)
      }
      input.click()
    },

    async send(raw) {
      const text = (raw ?? this.draft).trim()
      if ((!text && !this.attachment) || this.thinking) return
      const prompt = text || '请分析所选文件'
      const accountId = useWorkspaceStore().user?.id
      this.pushMessage('user', prompt)
      this.draft = ''
      this.thinking = true
      try {
        // 问候、日程/待办查询等自然对话优先在本地直接回答，避免落入“没有识别到操作”的提示。
        // 附件、澄清追问和已上传输入仍交给操作分析接口，避免打断正在进行的任务。
        if (!this.attachment && !this.clarificationPrompt && !this.input) {
          const reply = await answerConversation(prompt, {
            loadCalendar: getCalendar,
            loadTodos: getTodos,
          })
          if (reply) {
            this.pushMessage('ai', reply)
            return
          }
        }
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
          const questionText = analysis.questions?.map((question) => question.text).filter(Boolean).join('\n')
          this.pushMessage('ai', questionText || analysis.message || '请补充具体要求。')
          return
        }
        this.interactionId = null
        this.clarificationPrompt = ''
        this.questions = []
        this.input = null
        const candidates = prepareCandidates(analysis.candidates ?? [])
        if (analysis.kind === 'NO_ACTION' || !candidates.length) {
          const questionText = analysis.questions?.map((question) => question.text).filter(Boolean).join('\n')
          const fallback = analysis.kind === 'NO_ACTION'
            ? '我暂时没有理解你的意思，可以换个说法，或者直接问我「今天有什么安排」。'
            : '我暂时没有整理出可执行的候选操作。'
          this.pushMessage('ai', analysis.message || questionText || fallback)
          return
        }
        this.candidates = candidates
        this.currentPlan = { instruction: fullPrompt }
        this.task = { task: this.currentPlan, steps: [], operation: null }
        this.editingCandidates = true
        this.previewIntent = null
        this.undoDraft = null
        this.taskError = ''
        this.pushMessage('ai', '已整理候选操作，可逐项核对后预览。', { detail: { kind: 'candidates' } })
      } catch (error) {
        if (useWorkspaceStore().user?.id === accountId) this.pushMessage('ai', error.message)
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
        this.previewIntent = null
        this.pushMessage('ai', '已生成执行计划，请核对后确认。', {
          detail: {
            planId: result.id,
            steps: JSON.parse(JSON.stringify(this.task.steps)),
            verified: Boolean(this.task.verified),
          },
        })
      })
    },

    async openTask() {
      const plan = this.currentPlan
      this.task = plan?.id && this.task?.operation?.id === plan.id ? this.task : { task: plan, steps: [], operation: null }
      if (!plan?.id) return
      await this.withTaskRequest(() => this.refreshOperation(plan))
      // 旧版对话的计划消息没有详情快照，用刷新后的当前任务数据补全最后一条
      const lastPlan = [...this.messages].reverse()
        .find(m => m.role === 'ai' && m.text === '已生成执行计划，请核对后确认。')
      if (lastPlan && !lastPlan.detail && this.task?.steps?.length) {
        lastPlan.detail = {
          planId: plan.id,
          steps: JSON.parse(JSON.stringify(this.task.steps)),
          verified: Boolean(this.task.verified),
        }
      }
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

    closeTask() { this.task = null; this.undoDraft = null },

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
      if (this.currentPlan === plan && this.task) this.task = taskData(result, plan)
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
            await Promise.all([useWorkspaceStore().bootstrap(), useCalendarStore().load()])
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
        await Promise.all([useWorkspaceStore().bootstrap(), useCalendarStore().load()])
      })
    },

    confirmPending() {},
  },
})
