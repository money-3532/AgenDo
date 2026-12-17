<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import { useAiStore } from '@/stores/ai'

const props = defineProps({
  loading: { type: Boolean, default: false },
  phase: { type: String, default: null },
  historyOpen: { type: Boolean, default: false },
})
defineEmits(['cancel', 'toggle-history'])

const ai = useAiStore()
const menuOpen = ref(false)
const rootRef = ref(null)

const closeOnOutside = (event) => {
  if (menuOpen.value && rootRef.value && !rootRef.value.contains(event.target)) menuOpen.value = false
}

onMounted(() => document.addEventListener('pointerdown', closeOnOutside))
onBeforeUnmount(() => document.removeEventListener('pointerdown', closeOnOutside))

const prompts = [
  { icon: 'file-text', label: '分析这个文件' },
  { icon: 'square-check', label: '加到待办' },
  { icon: 'calendar-plus', label: '生成日程' },
  { icon: 'notebook-pen', label: '提取笔记内容' },
]

const canCancel = computed(() => !props.loading && ['READY', 'RUNNING', 'RECONCILING'].includes(props.phase))

const pickPrompt = (item) => {
  ai.draft = item.label
}

const attach = () => {
  menuOpen.value = false
  ai.pickAttachment()
}
</script>

<template>
  <footer ref="rootRef" class="composer">
    <div v-show="menuOpen" class="composer__menu">
      <button class="composer__prompt" type="button" @click="attach">
        <AppIcon name="paperclip" :size="13" />
        上传附件
      </button>
    </div>

    <div v-if="ai.attachment" class="composer__attachment">
      <AppIcon name="paperclip" :size="12" />
      <span>{{ ai.attachment.name }}</span>
      <button type="button" aria-label="移除附件" @click="ai.attachment = null">
        <AppIcon name="x" :size="12" />
      </button>
    </div>

    <div class="composer__suggestions">
      <button
        v-for="item in prompts"
        :key="item.label"
        class="composer__suggestion"
        type="button"
        @click="pickPrompt(item)"
      >
        <AppIcon :name="item.icon" :size="12" />
        {{ item.label }}
      </button>
    </div>

    <label class="composer__field">
      <button class="composer__icon" type="button" aria-label="添加内容" @click="menuOpen = !menuOpen">
        <AppIcon name="plus" :size="15" />
      </button>
      <button class="composer__icon" type="button" aria-label="添加附件" @click="ai.pickAttachment">
        <AppIcon name="paperclip" :size="15" />
      </button>
      <button class="composer__icon" type="button" aria-label="AI 辅助">
        <AppIcon name="sparkles" :size="15" />
      </button>
      <input
        v-model="ai.draft"
        type="text"
        placeholder="直接和 AgenDo 说，例如：今天下午三点我有什么事情？"
        @keyup.enter="ai.send()"
      />
      <button
        class="composer__send"
        type="button"
        aria-label="发送"
        :disabled="(!ai.draft.trim() && !ai.attachment) || ai.thinking"
        @click="ai.send()"
      >
        <AppIcon name="arrow-right" :size="14" />
      </button>
    </label>

    <div class="composer__foot">
      <button type="button" class="composer__link" :disabled="!canCancel" @click="$emit('cancel')">终止任务</button>
      <button type="button" class="composer__link" @click="$emit('toggle-history')">{{ historyOpen ? '返回任务' : '历史对话' }}</button>
    </div>
  </footer>
</template>

<style scoped>
.composer {
  position: relative;
  flex-shrink: 0;
  padding: var(--space-12) var(--space-20) var(--space-14);
  border-top: 1px solid var(--color-border);
}

.composer__menu {
  position: absolute;
  bottom: calc(100% - var(--space-12));
  left: var(--space-20);
  z-index: 3;
  display: flex;
  flex-direction: column;
  width: 200px;
  padding: var(--space-5);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-10);
  background: var(--color-bg-card);
  box-shadow: var(--shadow-hover);
}

.composer__prompt {
  display: flex;
  align-items: center;
  gap: var(--space-7);
  height: 30px;
  padding: 0 var(--space-8);
  border-radius: var(--radius-6);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  text-align: left;
}

.composer__prompt:hover {
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}

.composer__suggestions {
  display: flex;
  gap: var(--space-6);
  margin-bottom: var(--space-8);
  overflow-x: auto;
  scrollbar-width: none;
}

.composer__suggestions::-webkit-scrollbar {
  height: 0;
}

.composer__suggestion {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  flex-shrink: 0;
  height: 26px;
  padding: 0 var(--space-9);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-full);
  font-size: var(--font-size-10);
  white-space: nowrap;
  color: var(--color-text-secondary);
}

.composer__suggestion:hover {
  border-color: var(--color-border-selected);
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}

.composer__field {
  display: flex;
  align-items: center;
  gap: var(--space-6);
  height: 40px;
  padding: 0 var(--space-8);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-10);
  background: var(--color-bg-card);
}

.composer__attachment {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  margin-bottom: var(--space-6);
  padding: var(--space-5) var(--space-8);
  border-radius: var(--radius-6);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-10);
  color: var(--color-ai-button-text);
}

.composer__attachment span {
  flex: 1;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.composer__attachment button {
  display: flex;
  color: var(--color-text-muted);
}

.composer__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  flex-shrink: 0;
  border-radius: var(--radius-5);
  color: var(--color-text-muted);
}

.composer__icon:hover {
  background: var(--color-bg-page);
  color: var(--color-text-secondary);
}

.composer__field input {
  flex: 1;
  min-width: 0;
  font-size: var(--font-size-11);
}

.composer__field input::placeholder {
  color: var(--color-text-muted);
}

.composer__send {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  flex-shrink: 0;
  border-radius: var(--radius-full);
  background: var(--color-brand);
  color: var(--color-text-inverse);
}

.composer__send:disabled {
  background: var(--color-border-input);
  cursor: default;
}

.composer__foot {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: var(--space-24);
  padding-top: var(--space-8);
}

.composer__link {
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.composer__link:hover {
  color: var(--color-text-secondary);
}
</style>
