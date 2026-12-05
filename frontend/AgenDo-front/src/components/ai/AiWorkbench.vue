<script setup>
import { computed, ref } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import { TODAY_KEY, formatDateCN, formatTime, toDateKey } from '@/utils/date'
import { useAiStore } from '@/stores/ai'
import AiCandidateList from './AiCandidateList.vue'
import AiPlanPreview from './AiPlanPreview.vue'
import AiResultPanel from './AiResultPanel.vue'
import AiUndoSheet from './AiUndoSheet.vue'
import AiConfirmBar from './AiConfirmBar.vue'
import AiComposer from './AiComposer.vue'

const props = defineProps({
  taskData: { type: Object, default: null },
  loading: { type: Boolean, default: false },
})
defineEmits(['close', 'confirm', 'cancel', 'open-entry'])

const ai = useAiStore()
const showHistory = ref(false)

const task = computed(() => props.taskData?.task || null)
const steps = computed(() => props.taskData?.steps || [])
const phase = computed(() => props.taskData?.operation?.phase)
const doneCount = computed(() => steps.value.filter((step) => step.status === 'SUCCEEDED').length)
const phaseLabel = computed(() => ({ READY: '等待确认', RUNNING: '执行中', RECONCILING: '核实中', FINISHED: '已结束', DRAFT: '草稿' })[phase.value])

const createdLabel = computed(() => {
  const raw = task.value?.created_at
  if (!raw) return ''
  const stamp = toDateKey(new Date(raw)) === TODAY_KEY ? `今天 ${formatTime(raw)}` : `${formatDateCN(raw.slice(0, 10))} ${formatTime(raw)}`
  return `任务创建于 ${stamp}`
})
</script>

<template>
  <div v-if="taskData" class="ai-root">
    <div class="ai-root__mask" @click="$emit('close')"></div>

    <aside class="ai-drawer" role="dialog" aria-modal="true" aria-label="智能任务工作台">
      <header class="ai-drawer__head">
        <div class="ai-drawer__identity">
          <span class="ai-drawer__icon">
            <AppIcon name="sparkles" :size="15" />
          </span>
          <div class="ai-drawer__heading">
            <h2 class="ai-drawer__title">智能任务工作台</h2>
            <span class="ai-drawer__subtitle">{{ createdLabel }}</span>
          </div>
        </div>
        <button class="ai-drawer__close" type="button" aria-label="关闭" @click="$emit('close')">
          <AppIcon name="x" :size="17" />
        </button>
      </header>

      <div class="ai-drawer__body" :class="{ 'ai-drawer__body--loading': loading }">
        <section v-if="task && !showHistory" class="instruction">
          <span class="instruction__label">
            <AppIcon name="text-quote" :size="11" />
            你的原始指令
          </span>
          <p class="instruction__text">{{ task?.instruction }}</p>
        </section>
        <section v-else class="instruction" aria-live="polite">
          <p v-if="!ai.messages.length" class="instruction__text">输入你要处理的事项。</p>
          <p v-for="message in ai.messages" :key="message.id" class="instruction__text">{{ message.text }}</p>
        </section>

        <div v-if="phase" class="status-row">
          <span class="status-pill">{{ phaseLabel }}</span>
          <span class="status-row__text">已完成 {{ doneCount }} / {{ steps.length }} 步</span>
        </div>

        <AiCandidateList v-if="ai.editingCandidates && ai.candidates.length" :loading="loading" />

        <p v-if="ai.taskError" role="status">{{ ai.taskError }}</p>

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
      </div>

      <AiComposer :loading="loading" :phase="phase" @cancel="$emit('cancel')" @toggle-history="showHistory = !showHistory" />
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

.ai-drawer .step--waiting .step__icon {
  background: var(--color-tag-amber-bg);
  color: var(--color-tag-amber-text);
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

.ai-drawer .step--waiting .step__state {
  color: var(--color-tag-amber-text);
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
  width: var(--drawer-width);
  height: 100%;
  background: var(--color-bg-card);
  box-shadow: var(--shadow-drawer);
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

.ai-drawer__body {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: var(--space-14);
  padding: 0 var(--space-20) var(--space-20);
  overflow-y: auto;
}

.ai-drawer__body--loading {
  opacity: 0.6;
}

.instruction {
  display: flex;
  flex-direction: column;
  gap: var(--space-5);
  padding: var(--space-10) var(--space-12);
  border-radius: var(--radius-8);
  background: var(--color-bg-page);
}

.instruction__label {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.instruction__text {
  font-size: var(--font-size-11);
  line-height: 1.7;
  color: var(--color-text-primary);
}

.status-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.status-pill {
  padding: var(--space-3) var(--space-8);
  border-radius: var(--radius-4);
  background: var(--color-tag-amber-bg);
  font-size: var(--font-size-10);
  color: var(--color-tag-amber-text);
}

.status-row__text {
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}
</style>
