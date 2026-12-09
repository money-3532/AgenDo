<script setup>
import AppIcon from '@/components/ui/AppIcon.vue'

defineProps({
  messages: { type: Array, default: () => [] },
  thinking: { type: Boolean, default: false },
  questions: { type: Array, default: () => [] },
})
defineEmits(['pick'])

const prompts = [
  { icon: 'square-plus', label: '创建待办：提交季度报告' },
  { icon: 'calendar-plus', label: '添加日程：周一项目评审' },
  { icon: 'notebook-pen', label: '记录笔记：会议纪要' },
]

const timeLabel = (value) => {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return ''
  return `${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`
}
</script>

<template>
  <div class="conversation">
    <div v-if="!messages.length && !thinking" class="conversation__empty">
      <span class="conversation__badge">
        <AppIcon name="sparkles" :size="18" />
      </span>
      <h3 class="conversation__title">有什么可以帮你？</h3>
      <p class="conversation__hint">用一句话描述要处理的事项，我会先给出候选操作，确认后再执行。</p>
      <div class="conversation__prompts">
        <button v-for="item in prompts" :key="item.label" type="button" @click="$emit('pick', item.label)">
          <AppIcon :name="item.icon" :size="13" />
          {{ item.label }}
        </button>
      </div>
    </div>

    <div v-for="message in messages" :key="message.id" class="message" :class="`message--${message.role}`">
      <span v-if="message.role === 'ai'" class="message__avatar">
        <AppIcon name="sparkles" :size="12" />
      </span>
      <div class="message__bubble">
        <p class="message__text">{{ message.text }}</p>
        <span v-if="message.at" class="message__time">{{ timeLabel(message.at) }}</span>
      </div>
    </div>

    <div v-if="questions.length" class="questions">
      <span class="questions__label">需要你补充</span>
      <p v-for="question in questions" :key="question.id">{{ question.text }}</p>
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

.message__time {
  display: block;
  margin-top: var(--space-4);
  font-size: var(--font-size-9);
  color: var(--color-text-muted);
}

.message--user .message__time {
  text-align: right;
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
}
</style>
