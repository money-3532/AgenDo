<script setup>
import { computed, ref, watch, onUnmounted } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import { formatTime } from '@/utils/date'

const props = defineProps({
  messages: { type: Array, default: () => [] },
  thinking: { type: Boolean, default: false },
  questions: { type: Array, default: () => [] },
  autoOpenId: { type: [Number, String], default: null },
  editingCandidates: { type: Boolean, default: false },
})
const emit = defineEmits(['pick', 'send', 'typing', 'typed'])

const PLAN_TEXT = '已生成执行计划，请核对后确认。'
const CANDIDATE_TEXT = '已整理候选操作，可逐项核对后预览。'

/** 有快照，或旧版对话里的计划/候选消息（按文本识别）都显示任务详情入口 */
const hasDetail = (message) =>
  message.role === 'ai' && (Boolean(message.detail) || [PLAN_TEXT, CANDIDATE_TEXT].includes(message.text))

const openIds = ref([])

const isOpen = (message) => openIds.value.includes(message.id)

const toggle = (message) => {
  openIds.value = isOpen(message)
    ? openIds.value.filter(id => id !== message.id)
    : [...openIds.value, message.id]
}

/** 当前任务需要用户确认时自动展开对应的任务详情 */
watch(
  () => props.autoOpenId,
  (value) => {
    if (value === null || value === undefined || value === '') return
    const message = props.messages.find(item => item.id === value)
    if (message && hasDetail(message) && !isOpen(message)) openIds.value = [...openIds.value, message.id]
  },
  { immediate: true },
)

/** 离开候选编辑态后，自动折叠候选消息，避免残留的展开内容与计划消息重复出现执行计划 */
watch(
  () => props.editingCandidates,
  (value) => {
    if (value) return
    const candidateIds = new Set(props.messages.filter(m => m.text === CANDIDATE_TEXT).map(m => m.id))
    if (candidateIds.size) openIds.value = openIds.value.filter(id => !candidateIds.has(id))
  },
)

const detailCount = (message) => message.detail?.steps?.length || message.detail?.candidates?.length || 0
const detailUnit = (message) => (message.detail?.kind === 'candidates' ? '项' : '步')

const prompts = [
  { icon: 'calendar', label: '今天下午三点我有什么事情' },
  { icon: 'square-plus', label: '创建待办：提交季度报告' },
  { icon: 'calendar-plus', label: '添加日程：周一项目评审' },
  { icon: 'notebook-pen', label: '记录笔记：会议纪要' },
]

const timeLabel = (value) => formatTime(value)

/** 后端给多项匹配澄清会明确提示可回复“全部”，此时提供直接发送的确认入口 */
const offersSelectAll = computed(() =>
  props.questions.some((question) => /回复[“"]全部/.test(question?.text || '')),
)

/* ---------- AI 回答逐字打字效果 ---------- */
// 每条消息已显示的字符数，键为消息 id 的字符串形式
const typedLengths = ref({})
// 正在播放打字的消息 id -> 定时器句柄
const typingTimers = new Map()
const keyOf = (id) => String(id)

const stopTyping = (id) => {
  const timer = typingTimers.get(keyOf(id))
  if (timer) {
    clearTimeout(timer)
    typingTimers.delete(keyOf(id))
  }
}

const isTyping = (id) => typingTimers.has(keyOf(id))

const startTyping = (message) => {
  const id = keyOf(message.id)
  const full = message.text?.length ?? 0
  stopTyping(message.id)
  if (!full) {
    typedLengths.value = { ...typedLengths.value, [id]: 0 }
    emit('typed', message.id)
    return
  }
  typedLengths.value = { ...typedLengths.value, [id]: 0 }
  // 总时长随文本长度自适应，限制在 350ms ~ 1400ms，避免太短无感或太长拖沓
  const totalMs = Math.min(1400, Math.max(350, full * 22))
  const interval = 28
  const charsPerTick = Math.max(1, Math.round((full / totalMs) * interval))
  let len = 0
  const tick = () => {
    len = Math.min(full, len + charsPerTick)
    typedLengths.value = { ...typedLengths.value, [id]: len }
    emit('typing', message.id)
    if (len >= full) {
      typingTimers.delete(id)
      emit('typed', message.id)
      return
    }
    typingTimers.set(id, setTimeout(tick, interval))
  }
  typingTimers.set(id, setTimeout(tick, interval))
}

// 满足条件时启动某条消息的打字：已过思考阶段、未在打字、尚未打完
const ensureTyping = (message) => {
  if (!message.streaming || message.thinking) return
  if (isTyping(message.id)) return
  const id = keyOf(message.id)
  const full = message.text?.length ?? 0
  if ((typedLengths.value[id] ?? 0) >= full) {
    // 空文本或已打完：通知 store 清除流式标记，避免一直停留在未完成态
    emit('typed', message.id)
    return
  }
  startTyping(message)
}

// 消息变化时：
// - 新出现的 AI 消息：思考阶段先占位（长度 0）不打字，思考结束后由 ensureTyping 启动；非流式直接全文
// - 已存在的消息：思考结束 / 文本被替换时按需启动或同步
watch(
  () => props.messages,
  (msgs) => {
    const next = { ...typedLengths.value }
    const seen = new Set()
    let changed = false
    msgs.forEach((message) => {
      const id = keyOf(message.id)
      seen.add(id)
      const full = message.text?.length ?? 0
      if (next[id] === undefined) {
        if (message.role === 'ai' && message.streaming) {
          next[id] = 0
          changed = true
          if (!message.thinking) ensureTyping(message)
        } else {
          next[id] = full
          changed = true
        }
      } else if (message.streaming) {
        ensureTyping(message)
      } else if (next[id] !== full && !isTyping(message.id)) {
        // 非流式消息文本被替换（如计划状态同步），直接完整显示
        next[id] = full
        changed = true
      }
    })
    Object.keys(next).forEach((id) => {
      if (!seen.has(id)) {
        stopTyping(Number(id))
        delete next[id]
        changed = true
      }
    })
    if (changed) typedLengths.value = next
  },
  { deep: true, immediate: true },
)

onUnmounted(() => {
  typingTimers.forEach((timer) => clearTimeout(timer))
  typingTimers.clear()
})

const displayText = (message) => {
  if (message.thinking) return ''
  const full = message.text ?? ''
  const len = typedLengths.value[keyOf(message.id)]
  if (len === undefined) return full
  return full.slice(0, len)
}

const isMessageTyping = (message) => {
  if (!message.streaming || message.thinking) return false
  const full = message.text?.length ?? 0
  const len = typedLengths.value[keyOf(message.id)]
  return len !== undefined && len < full
}
</script>

<template>
  <div class="conversation">
    <div v-if="!messages.length && !thinking" class="conversation__empty">
      <span class="conversation__badge">
        <AppIcon name="sparkles" :size="18" />
      </span>
      <h3 class="conversation__title">有什么可以帮你？</h3>
      <p class="conversation__hint">可以和我聊天，也可以直接说要处理的事项；涉及修改时我会先给出候选操作，确认后再执行。</p>
      <div class="conversation__prompts">
        <button v-for="item in prompts" :key="item.label" type="button" @click="$emit('pick', item.label)">
          <AppIcon :name="item.icon" :size="13" />
          {{ item.label }}
        </button>
      </div>
    </div>

    <template v-for="message in messages" :key="message.id">
      <div class="message" :class="`message--${message.role}`">
        <span v-if="message.role === 'ai'" class="message__avatar">
          <AppIcon name="sparkles" :size="12" />
        </span>
        <div class="message__bubble">
          <p v-if="message.thinking" class="message__thinking">
            <span class="message__thinking-spinner"></span>
            正在思考…
          </p>
          <p v-else class="message__text" :class="{ 'message__text--typing': isMessageTyping(message) }">{{ displayText(message) }}</p>
          <span v-if="message.at" class="message__time">{{ timeLabel(message.at) }}</span>
        </div>
      </div>

      <div v-if="hasDetail(message)" class="message__detail">
        <button
          class="message__detail-toggle"
          type="button"
          :aria-expanded="isOpen(message)"
          @click="toggle(message)"
        >
          <AppIcon
            name="chevron-down"
            :size="11"
            class="message__detail-icon"
            :class="{ 'message__detail-icon--open': isOpen(message) }"
          />
          任务详情{{ detailCount(message) ? ` · ${detailCount(message)} ${detailUnit(message)}` : '' }}
        </button>
        <div v-if="isOpen(message)" class="message__detail-body">
          <slot name="detail" :message="message" />
        </div>
      </div>
    </template>

    <div v-if="questions.length" class="questions">
      <span class="questions__label">需要你补充</span>
      <p v-for="question in questions" :key="question.id">{{ question.text }}</p>
      <button
        v-if="offersSelectAll"
        class="questions__reply"
        type="button"
        :disabled="thinking"
        @click="$emit('send', '全部')"
      >
        全部处理
      </button>
    </div>

    <div v-if="thinking" class="message message--ai">
      <span class="message__avatar">
        <AppIcon name="sparkles" :size="12" />
      </span>
      <div class="message__bubble message__bubble--typing">
        <i></i><i></i><i></i>
        <span>正在分析…</span>
      </div>
    </div>
  </div>
</template>

<style scoped>
.conversation {
  display: flex;
  flex-direction: column;
  gap: var(--space-10);
}

.conversation__empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--space-8);
  padding: var(--space-32) var(--space-16);
  text-align: center;
}

.conversation__badge {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 38px;
  height: 38px;
  border-radius: var(--radius-full);
  background: var(--color-ai-button-bg);
  color: var(--color-brand);
}

.conversation__title {
  font-size: var(--font-size-14);
  font-weight: var(--font-weight-bold);
  color: var(--color-text-primary);
}

.conversation__hint {
  max-width: 260px;
  font-size: var(--font-size-11);
  line-height: 1.7;
  color: var(--color-text-secondary);
}

.conversation__prompts {
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
  width: 100%;
  margin-top: var(--space-8);
}

.conversation__prompts button {
  display: flex;
  align-items: center;
  gap: var(--space-7);
  padding: var(--space-9) var(--space-12);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-8);
  background: var(--color-bg-card);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  text-align: left;
}

.conversation__prompts button:hover {
  border-color: var(--color-border-selected);
  color: var(--color-text-primary);
}

.message {
  display: flex;
  align-items: flex-start;
  gap: var(--space-7);
}

.message--user {
  justify-content: flex-end;
}

.message__avatar {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  flex-shrink: 0;
  border-radius: var(--radius-full);
  background: var(--color-ai-button-bg);
  color: var(--color-brand);
}

.message__bubble {
  max-width: 82%;
  padding: var(--space-9) var(--space-12);
  border-radius: var(--radius-10);
  background: var(--color-bg-page);
}

.message--user .message__bubble {
  background: var(--color-ai-button-bg);
}

.message__text {
  font-size: var(--font-size-11);
  line-height: 1.7;
  color: var(--color-text-primary);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

/* 思考阶段：转圈 + 文案，模拟模型推理耗时 */
.message__thinking {
  display: flex;
  align-items: center;
  gap: var(--space-6);
  margin: 0;
  font-size: var(--font-size-11);
  line-height: 1.7;
  color: var(--color-text-secondary);
}

.message__thinking-spinner {
  width: 12px;
  height: 12px;
  flex-shrink: 0;
  border: 2px solid var(--color-border);
  border-top-color: var(--color-brand);
  border-radius: 50%;
  animation: thinking-spin 0.8s linear infinite;
}

@keyframes thinking-spin {
  to { transform: rotate(360deg); }
}

/* 打字中的 AI 回答：末尾显示闪烁光标，模拟动态生成 */
.message__text--typing::after {
  content: '';
  display: inline-block;
  width: 2px;
  height: 1em;
  margin-left: 2px;
  background: var(--color-brand);
  vertical-align: -2px;
  animation: caret-blink 0.9s steps(1) infinite;
}

@keyframes caret-blink {
  50% { opacity: 0; }
}

.message__time {
  display: block;
  margin-top: var(--space-4);
  font-size: var(--font-size-9);
  color: var(--color-text-muted);
}

.message--user .message__time {
  text-align: right;
}

/* 任务详情：挂在对应 AI 消息下方，默认折叠 */
.message__detail {
  display: flex;
  flex-direction: column;
  gap: var(--space-8);
  padding-left: calc(22px + var(--space-7));
}

.message__detail-toggle {
  display: inline-flex;
  align-items: center;
  align-self: flex-start;
  gap: var(--space-4);
  height: 24px;
  padding: 0 var(--space-10);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-full);
  background: var(--color-bg-card);
  font-size: var(--font-size-10);
  color: var(--color-text-secondary);
  transition: border-color 0.15s ease, background 0.15s ease, color 0.15s ease;
}

.message__detail-toggle:hover {
  border-color: var(--color-brand);
  background: var(--color-bg-input);
  color: var(--color-brand);
}

.message__detail-icon {
  transition: transform 0.15s ease;
}

.message__detail-icon--open {
  transform: rotate(180deg);
}

.message__detail-body {
  display: flex;
  flex-direction: column;
  gap: var(--space-10);
}

.message__bubble--typing {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.message__bubble--typing i {
  width: 5px;
  height: 5px;
  border-radius: var(--radius-full);
  background: var(--color-text-muted);
  animation: typing 1.1s infinite ease-in-out;
}

.message__bubble--typing i:nth-child(2) {
  animation-delay: 0.15s;
}

.message__bubble--typing i:nth-child(3) {
  animation-delay: 0.3s;
}

.message__bubble--typing span {
  margin-left: var(--space-4);
}

@keyframes typing {
  0%, 80%, 100% { opacity: 0.25; transform: translateY(0); }
  40% { opacity: 1; transform: translateY(-2px); }
}

.questions {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: var(--space-5);
  padding: var(--space-10) var(--space-12);
  border: 1px dashed var(--color-border-input);
  border-radius: var(--radius-10);
}

.questions__label {
  font-size: var(--font-size-9);
  color: var(--color-text-muted);
}

.questions p {
  padding: var(--space-5) var(--space-9);
  border-radius: var(--radius-full);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-10);
  line-height: 1.6;
  color: var(--color-ai-button-text);
  white-space: pre-line;
}

.questions__reply {
  padding: var(--space-6) var(--space-12);
  border: 1px solid var(--color-border-selected);
  border-radius: var(--radius-full);
  background: var(--color-bg-card);
  font-size: var(--font-size-10);
  font-weight: var(--font-weight-medium);
  color: var(--color-ai-button-text);
}

.questions__reply:hover:not(:disabled) {
  background: var(--color-ai-button-bg);
}

.questions__reply:disabled {
  opacity: 0.55;
}
</style>
