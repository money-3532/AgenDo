<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import { TODAY_KEY, formatDateCN, formatTime, toDateKey } from '@/utils/date'
import { useAiStore } from '@/stores/ai'
import AiCandidateList from './AiCandidateList.vue'
import AiCandidateCard from './AiCandidateCard.vue'
import AiPlanPreview from './AiPlanPreview.vue'
import AiResultPanel from './AiResultPanel.vue'
import AiUndoSheet from './AiUndoSheet.vue'
import AiConfirmBar from './AiConfirmBar.vue'
import AiComposer from './AiComposer.vue'
import AiConversation from './AiConversation.vue'
import AiStatusBar from './AiStatusBar.vue'
import AiSessionList from './AiSessionList.vue'

const props = defineProps({
  taskData: { type: Object, default: null },
  loading: { type: Boolean, default: false },
})
defineEmits(['close', 'confirm', 'cancel', 'open-entry'])

const ai = useAiStore()
const sessionsCollapsed = ref(false)
const bodyRef = ref(null)
const activeIndex = ref(0)


const messageNodes = () => Array.from(bodyRef.value?.querySelectorAll('.message') || [])

const hoverIndex = ref(-1)
const tipPosition = ref({ top: 0, left: 0 })

/** 悬浮到圆点时在右侧显示该条提问的完整内容 */
const showTip = (index, event) => {
  const rect = event.currentTarget.getBoundingClientRect()
  hoverIndex.value = index
  tipPosition.value = {
    left: rect.right + 10,
    top: Math.min(Math.max(rect.top + rect.height / 2, 96), window.innerHeight - 96),
  }
}

const hideTip = () => {
  hoverIndex.value = -1
}

/** 只记录用户发出的消息 */
const userMessages = computed(() => ai.messages.filter(message => message.role === 'user'))

const userNodes = () => {
  const nodes = messageNodes()
  return nodes.filter((node, i) => ai.messages[i]?.role === 'user')
}

/** 滚动时高亮当前可视区域最上方的那条提问 */
const onBodyScroll = () => {
  const container = bodyRef.value
  const nodes = userNodes()
  if (!container || !nodes.length) return
  const bodyTop = container.getBoundingClientRect().top
  let index = 0
  nodes.forEach((node, i) => {
    if (node.getBoundingClientRect().top - bodyTop <= 24) index = i
  })
  activeIndex.value = index
}

/** 点击圆点滚动到对应提问 */
const jumpTo = (index) => {
  const container = bodyRef.value
  const node = userNodes()[index]
  if (!container || !node) return
  const offset = node.getBoundingClientRect().top - container.getBoundingClientRect().top
  container.scrollTo({ top: container.scrollTop + offset - 12, behavior: 'smooth' })
  activeIndex.value = index
}

const tipText = (message) => (message?.text || '').replace(/\s+/g, ' ').trim() || '对话记录'

/** 打字过程中若用户停留在底部附近则自动跟随滚动，避免逐字新增内容被推出视口 */
const onTyping = () => {
  const el = bodyRef.value
  if (!el) return
  if (el.scrollHeight - el.scrollTop - el.clientHeight < 80) {
    el.scrollTop = el.scrollHeight
  }
}

/** 「返回当前任务」：从历史计划核对视图回到当前任务 */
const backToCurrent = () => {
  if (ai.historyViewId) ai.returnToCurrent()
}

const task = computed(() => props.taskData?.task || null)
const steps = computed(() => props.taskData?.steps || [])
const phase = computed(() => props.taskData?.operation?.phase)
const doneCount = computed(() => steps.value.filter((step) => step.status === 'SUCCEEDED').length)
const stopReason = computed(() => props.taskData?.operation?.stopReason || '')

const noticeIcon = computed(() => ({
  running: 'hourglass', success: 'check', info: 'info',
}[ai.verifyNotice?.tone] || 'info'))

const PLAN_TEXT = '已生成执行计划，请核对后确认。'
const CANDIDATE_TEXT = '已整理候选操作，可逐项核对后预览。'

const lastAiMessage = (text) => [...ai.messages].reverse().find(m => m.role === 'ai' && m.text === text)

/** 当前任务仍需确认或正在执行时，自动展开对应消息里的任务详情 */
const autoOpenMessageId = computed(() => {
  if (ai.editingCandidates) return lastAiMessage(CANDIDATE_TEXT)?.id ?? null
  if (['READY', 'RUNNING'].includes(phase.value) && task.value?.id) {
    const match = ai.messages.filter(m =>
      m.role === 'ai' && m.text === PLAN_TEXT && (!m.detail?.planId || m.detail.planId === task.value.id))
    return match.at(-1)?.id ?? null
  }
  return null
})

/** 同一计划编号的多条预览消息仅最新一条作为实时计划，其余按快照展示，避免重复的实时预览与确认入口 */
const livePlanMessageId = computed(() => {
  if (!task.value?.id) return null
  const matches = ai.messages.filter(m => m.role === 'ai' && m.detail?.planId === task.value.id)
  return matches.at(-1)?.id ?? null
})

/** 当前任务（含旧版对话里最后一条计划消息）展示实时面板；候选消息仅在编辑态展示候选面板，其余展示快照 */
const isLiveDetail = (message) => {
  if (message.detail?.planId) return message.id === livePlanMessageId.value
  if (message.text === PLAN_TEXT && !message.detail) {
    return Boolean(task.value?.id && lastAiMessage(PLAN_TEXT)?.id === message.id)
  }
  // 候选消息仅在编辑候选阶段展示实时面板；预览后不再渲染，避免与计划消息重复出现执行计划
  if (message.text === CANDIDATE_TEXT) return ai.editingCandidates && lastAiMessage(CANDIDATE_TEXT)?.id === message.id
  return false
}

const createdLabel = computed(() => {
  const raw = task.value?.created_at
  if (!raw) return ''
  const stamp = toDateKey(new Date(raw)) === TODAY_KEY ? `今天 ${formatTime(raw)}` : `${formatDateCN(raw.slice(0, 10))} ${formatTime(raw)}`
  return `任务创建于 ${stamp}`
})

watch(
  () => [ai.messages.length, ai.thinking, phase.value, ai.editingCandidates, ai.undoDraft],
  async () => {
    await nextTick()
    bodyRef.value?.scrollTo({ top: bodyRef.value.scrollHeight, behavior: 'smooth' })
    activeIndex.value = Math.max(userMessages.value.length - 1, 0)
  },
)
</script>

<template>
  <div v-if="taskData" class="ai-root">
    <div class="ai-root__mask" @click="$emit('close')"></div>

    <aside class="ai-drawer" :class="{ 'ai-drawer--wide': !sessionsCollapsed }" role="dialog" aria-modal="true" aria-label="智能任务工作台">
      <header class="ai-drawer__head">
        <div class="ai-drawer__identity">
          <span class="ai-drawer__icon">
            <AppIcon name="sparkles" :size="15" />
          </span>
          <div class="ai-drawer__heading">
            <h2 class="ai-drawer__title">智能任务工作台</h2>
            <span class="ai-drawer__subtitle">{{ createdLabel || (steps.length ? `共 ${steps.length} 个步骤` : '先分析，后执行') }}</span>
          </div>
        </div>
        <button class="ai-drawer__close" type="button" aria-label="关闭" @click="$emit('close')">
          <AppIcon name="x" :size="17" />
        </button>
      </header>

      <div class="ai-drawer__main">
        <AiSessionList :collapsed="sessionsCollapsed" @toggle="sessionsCollapsed = !sessionsCollapsed" />

        <div class="ai-drawer__content">
        <nav v-if="userMessages.length" class="ai-rail" aria-label="我的提问记录">
          <button
            v-for="(message, index) in userMessages"
            :key="message.id"
            class="ai-rail__dot"
            :class="{ 'ai-rail__dot--active': index === activeIndex }"
            type="button"
            :aria-label="`跳到第 ${index + 1} 条提问`"
            :aria-current="index === activeIndex ? 'true' : undefined"
            @click="jumpTo(index)"
            @mouseenter="showTip(index, $event)"
            @mouseleave="hideTip"
            @focus="showTip(index, $event)"
            @blur="hideTip"
          ></button>
        </nav>

        <div
          v-if="hoverIndex >= 0 && userMessages[hoverIndex]"
          class="ai-rail-tip"
          :style="{ top: `${tipPosition.top}px`, left: `${tipPosition.left}px` }"
        >{{ tipText(userMessages[hoverIndex]) }}</div>

        <div
          ref="bodyRef"
          class="ai-drawer__body"
          :class="{ 'ai-drawer__body--loading': loading, 'ai-drawer__body--railed': ai.messages.length }"
          @scroll.passive="onBodyScroll"
        >
          <p v-if="ai.verifyNotice" class="ai-notice" :class="`ai-notice--${ai.verifyNotice.tone}`" role="status">
            <AppIcon :name="noticeIcon" :size="12" />
            {{ ai.verifyNotice.text }}
          </p>
        <AiConversation
          :messages="ai.messages"
          :thinking="ai.thinking"
          :questions="ai.questions"
          :auto-open-id="autoOpenMessageId"
          :editing-candidates="ai.editingCandidates"
          @pick="(text) => (ai.draft = text)"
          @typing="onTyping"
          @typed="(id) => ai.markStreamed(id)"
        >
          <template #detail="{ message }">
            <template v-if="isLiveDetail(message)">
              <AiStatusBar
                v-if="phase"
                :phase="phase"
                :done-count="doneCount"
                :total="steps.length"
                :stop-reason="stopReason"
              />

              <AiCandidateList v-if="ai.editingCandidates && ai.candidates.length" :loading="loading" />

              <AiPlanPreview
                v-if="steps.length && !ai.editingCandidates"
                :steps="steps"
                @open-entry="id => $emit('open-entry', id)"
              />

              <AiResultPanel v-if="phase && !ai.editingCandidates" :task-data="taskData" :loading="loading" />

              <AiUndoSheet v-if="ai.undoDraft" :loading="loading" />

              <AiConfirmBar
                v-if="phase === 'READY' && taskData.verified && !ai.editingCandidates"
                :count="steps.length"
                :loading="loading"
                @confirm="$emit('confirm')"
              />
            </template>
            <template v-else-if="message.detail?.kind === 'candidates' && message.detail.candidates?.length">
              <section class="plan">
                <header class="plan__head">
                  <h3 class="plan__title">核对候选操作</h3>
                  <span class="plan__note">共 {{ message.detail.candidates.length }} 项</span>
                </header>
                <AiCandidateCard
                  v-for="(candidate, index) in message.detail.candidates"
                  :key="candidate.stepId"
                  :index="index"
                  :candidate="candidate"
                  readonly
                  disabled
                />
              </section>
            </template>
            <template v-else-if="message.detail?.steps?.length">
              <AiPlanPreview
                :steps="message.detail.steps"
                @open-entry="id => $emit('open-entry', id)"
              />
              <button
                v-if="message.detail.planId"
                class="ai-detail-verify"
                type="button"
                :disabled="loading || ai.taskLoading"
                @click="ai.openTask(message.detail.planId)"
              >刷新结果</button>
            </template>
            <p v-else class="ai-detail-empty">该任务来自旧版对话记录，未保存可展开的步骤详情。</p>
          </template>
        </AiConversation>

        <button
          v-if="ai.historyViewId && task"
          class="ai-drawer__back"
          type="button"
          @click="backToCurrent"
        >返回当前任务</button>

        <p v-if="ai.taskError" class="ai-error" role="status">
          <AppIcon name="alert-triangle" :size="12" />
          {{ ai.taskError }}
        </p>
        </div>
        </div>
      </div>

      <AiComposer
        :loading="loading"
        :phase="phase"
        :history-open="!sessionsCollapsed"
        @cancel="$emit('cancel')"
        @toggle-history="sessionsCollapsed = !sessionsCollapsed"
      />
    </aside>
  </div>
</template>

<style src="@/styles/resource-panel.css"></style>

<!-- 子组件共用的计划与步骤样式，限定在抽屉范围内避免外泄 -->
<style>
.ai-drawer .plan {
  display: flex;
  flex-direction: column;
  gap: var(--space-7);
}

.ai-drawer .plan__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.ai-drawer .plan__title {
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-bold);
  color: var(--color-text-primary);
}

.ai-drawer .plan__note {
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.ai-drawer .step {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  padding: var(--space-9) var(--space-10);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-8);
}

.ai-drawer .step--waiting {
  border-color: var(--color-step-pending-border);
  background: var(--color-step-pending-bg);
}

.ai-drawer .step--running {
  border-color: var(--color-border-selected);
  background: var(--color-bg-active);
}

.ai-drawer .step--failed {
  border-color: var(--color-danger-text);
}

.ai-drawer .step--unknown {
  border-color: var(--color-step-pending-border);
}

.ai-drawer .step--skipped {
  opacity: 0.7;
}

/* 手动「刷新结果」后状态发生变更的步骤：品牌色描边 + 呼吸脉冲，5 秒后由 store 清除高亮 */
.ai-drawer .step--highlight {
  border-color: var(--color-brand);
  background: var(--color-bg-active);
  box-shadow: 0 0 0 1px var(--color-brand);
  animation: step-highlight-pulse 1.8s ease-in-out;
}

@keyframes step-highlight-pulse {
  0% { box-shadow: 0 0 0 1px var(--color-brand); }
  50% { box-shadow: 0 0 0 3px var(--color-brand); }
  100% { box-shadow: 0 0 0 1px var(--color-brand); }
}

.ai-drawer .step__updated {
  padding: 1px var(--space-6);
  border-radius: var(--radius-full);
  background: var(--color-tag-blue-bg);
  font-size: var(--font-size-9);
  color: var(--color-tag-blue-text);
  white-space: nowrap;
}

.ai-drawer .step__head {
  display: flex;
  align-items: center;
  gap: var(--space-6);
}

.ai-drawer .step__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 15px;
  height: 15px;
  flex-shrink: 0;
  border-radius: var(--radius-full);
  background: var(--color-tag-green-bg);
  color: var(--color-tag-green-text);
}

.ai-drawer .step--waiting .step__icon,
.ai-drawer .step--unknown .step__icon {
  background: var(--color-tag-amber-bg);
  color: var(--color-tag-amber-text);
}

.ai-drawer .step--running .step__icon {
  background: var(--color-tag-blue-bg);
  color: var(--color-tag-blue-text);
}

.ai-drawer .step--failed .step__icon {
  background: var(--color-tag-neutral-bg);
  color: var(--color-danger-text);
}

.ai-drawer .step--skipped .step__icon {
  background: var(--color-chip-neutral-bg);
  color: var(--color-text-muted);
}

.ai-drawer .step__name {
  flex: 1;
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-primary);
}

.ai-drawer .step__state {
  font-size: var(--font-size-9);
  color: var(--color-tag-green-text);
}

.ai-drawer .step--waiting .step__state,
.ai-drawer .step--unknown .step__state {
  color: var(--color-tag-amber-text);
}

.ai-drawer .step--running .step__state {
  color: var(--color-tag-blue-text);
}

.ai-drawer .step--failed .step__state {
  color: var(--color-danger-text);
}

.ai-drawer .step--skipped .step__state {
  color: var(--color-text-muted);
}

.ai-drawer .step__tool {
  padding-left: var(--space-20);
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.ai-drawer .step__summary {
  padding-left: var(--space-20);
  font-size: var(--font-size-10);
  line-height: 1.6;
  color: var(--color-text-secondary);
}

.ai-drawer .step__reason {
  padding-left: var(--space-20);
  font-size: var(--font-size-10);
  line-height: 1.6;
  color: var(--color-danger-text);
}

.ai-drawer .ai-confirm {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: var(--space-6);
  flex-shrink: 0;
  height: 34px;
  border-radius: var(--radius-8);
  background: var(--color-brand);
  font-size: var(--font-size-12);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}

.ai-drawer .ai-confirm:hover {
  background: var(--color-brand-hover);
}

.ai-drawer .ai-confirm:disabled {
  opacity: 0.6;
  cursor: default;
}
</style>

<style scoped>
.ai-root {
  position: fixed;
  inset: 0;
  z-index: 45;
}

.ai-root__mask {
  position: absolute;
  inset: 0;
  background: var(--color-mask);
}

.ai-drawer {
  position: absolute;
  top: 0;
  right: 0;
  display: flex;
  flex-direction: column;
  width: clamp(440px, 48vw, 780px);
  height: 100%;
  background: var(--color-bg-card);
  box-shadow: var(--shadow-drawer);
}

/* 会话侧栏展开时给右侧内容区留出足够宽度 */
.ai-drawer--wide {
  width: clamp(640px, 62vw, 980px);
}

.ai-drawer__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-shrink: 0;
  padding: var(--space-16) var(--space-20) var(--space-12);
}

.ai-drawer__identity {
  display: flex;
  align-items: center;
  gap: var(--space-8);
}

.ai-drawer__icon {
  display: flex;
  color: var(--color-brand);
}

.ai-drawer__heading {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
}

.ai-drawer__title {
  font-size: var(--font-size-13);
  font-weight: var(--font-weight-bold);
  color: var(--color-text-primary);
}

.ai-drawer__subtitle {
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.ai-drawer__close {
  display: flex;
  color: var(--color-text-secondary);
}

.ai-drawer__main {
  position: relative;
  display: flex;
  flex: 1;
  min-height: 0;
}

/* 会话侧栏右侧的内容容器：圆点导航与消息区的定位参照 */
.ai-drawer__content {
  position: relative;
  display: flex;
  flex: 1;
  min-width: 0;
}

/* 左侧对话记录导航：圆点随滚动高亮，hover 显示消息摘要 */
.ai-rail {
  position: absolute;
  top: var(--space-4);
  bottom: var(--space-4);
  left: var(--space-14);
  z-index: 2;
  display: flex;
  flex-direction: column;
  gap: var(--space-6);
  padding: var(--space-4) 0;
  overflow-y: auto;
  overscroll-behavior: contain;
  scrollbar-width: thin;
  scrollbar-color: transparent transparent;
}

/* 圆点列过长时自身滚动，滚动条默认隐藏、悬浮时淡显 */
.ai-rail:hover {
  scrollbar-color: var(--color-border) transparent;
}

.ai-rail::-webkit-scrollbar {
  width: 6px;
}

.ai-rail::-webkit-scrollbar-thumb {
  border: 2px solid transparent;
  border-radius: var(--radius-full);
  background-clip: padding-box;
}

.ai-rail:hover::-webkit-scrollbar-thumb {
  background-color: var(--color-border);
}

.ai-rail__dot {
  position: relative;
  width: 8px;
  height: 8px;
  flex-shrink: 0;
  border-radius: var(--radius-full);
  background: var(--color-border);
  transition: background 0.15s ease, transform 0.15s ease;
}

/* 扩大点击热区，避免 8px 圆点难以命中 */
.ai-rail__dot::after {
  content: '';
  position: absolute;
  inset: -4px -6px;
}

.ai-rail__dot:hover,
.ai-rail__dot:focus-visible {
  background: var(--color-text-muted);
  transform: scale(1.25);
}

.ai-rail__dot--active,
.ai-rail__dot--active:hover {
  background: var(--color-text-primary);
}

/* 悬浮预览：固定定位，不受圆点列滚动容器裁剪 */
.ai-rail-tip {
  position: fixed;
  z-index: 60;
  width: max-content;
  max-width: 240px;
  padding: var(--space-8) var(--space-10);
  border-radius: var(--radius-8);
  background: var(--color-text-primary);
  font-size: var(--font-size-11);
  line-height: 1.6;
  color: var(--color-text-inverse);
  text-align: left;
  word-break: break-word;
  white-space: normal;
  box-shadow: var(--shadow-hover);
  pointer-events: none;
  transform: translateY(-50%);
  animation: ai-rail-tip-in 0.12s ease-out;
}

/* 指向圆点的小三角 */
.ai-rail-tip::before {
  content: '';
  position: absolute;
  top: 50%;
  left: -3px;
  width: 8px;
  height: 8px;
  border-radius: 2px;
  background: var(--color-text-primary);
  transform: translateY(-50%) rotate(45deg);
}

@keyframes ai-rail-tip-in {
  from {
    opacity: 0;
    transform: translateY(-50%) scale(0.96);
  }
  to {
    opacity: 1;
    transform: translateY(-50%) scale(1);
  }
}

.ai-drawer__body {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: var(--space-14);
  padding: 0 var(--space-20) var(--space-20);
  overflow-y: auto;
}

.ai-drawer__body--railed {
  padding-left: var(--space-32);
}

.ai-drawer__body--loading {
  opacity: 0.6;
}

.ai-drawer__back {
  align-self: flex-start;
  font-size: var(--font-size-10);
  color: var(--color-text-link);
}

.ai-detail-empty {
  margin: 0;
  font-size: var(--font-size-10);
  line-height: 1.6;
  color: var(--color-text-muted);
}

.ai-error {
  display: flex;
  align-items: flex-start;
  gap: var(--space-6);
  padding: var(--space-8) var(--space-10);
  border-radius: var(--radius-8);
  background: var(--color-tag-neutral-bg);
  font-size: var(--font-size-10);
  line-height: 1.6;
  color: var(--color-danger-text);
}

/* 刷新结果的瞬时反馈条：吸顶保证滚动到下方点击时也可见 */
.ai-notice {
  position: sticky;
  top: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  gap: var(--space-6);
  margin-bottom: var(--space-8);
  padding: var(--space-8) var(--space-10);
  border-radius: var(--radius-8);
  font-size: var(--font-size-10);
  line-height: 1.6;
}

.ai-notice--info {
  background: var(--color-tag-neutral-bg);
  color: var(--color-text-secondary);
}

.ai-notice--success {
  background: var(--color-tag-green-bg);
  color: var(--color-tag-green-text);
}

.ai-notice--running {
  background: var(--color-tag-blue-bg);
  color: var(--color-tag-blue-text);
}

/* 历史计划快照下的「刷新结果」按钮 */
.ai-detail-verify {
  align-self: flex-start;
  height: 26px;
  padding: 0 var(--space-12);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-6);
  background: var(--color-bg-card);
  font-size: var(--font-size-10);
  color: var(--color-text-secondary);
  transition: border-color 0.15s ease, color 0.15s ease;
}

.ai-detail-verify:hover {
  border-color: var(--color-brand);
  color: var(--color-brand);
}

.ai-detail-verify:disabled {
  opacity: 0.6;
  cursor: default;
}
</style>
