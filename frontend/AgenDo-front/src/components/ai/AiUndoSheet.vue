<script setup>
import AppIcon from '@/components/ui/AppIcon.vue'
import { useAiStore } from '@/stores/ai'

defineProps({ loading: { type: Boolean, default: false } })

const ai = useAiStore()
const typeLabel = (type) => ({ TODO: '待办', NOTE: '备忘', CALENDAR_EVENT: '日程', CALENDAR_SERIES: '日程系列', ASSET: '文件' }[type] || '事项')
</script>

<template>
  <section v-if="ai.undoDraft" class="undo">
    <header class="undo__head">
      <h3 class="undo__title">撤销范围</h3>
      <span class="undo__note">共 {{ ai.undoDraft.steps.length }} 项</span>
    </header>

    <p v-if="!ai.undoDraft.steps.length" class="undo__empty">当前没有可撤销的步骤</p>

    <ul v-else class="undo__list">
      <li v-for="step in ai.undoDraft.steps" :key="step.stepId" class="undo__step">
        <span class="undo__type">{{ typeLabel(step.target?.type) }}</span>
        <span class="undo__summary">{{ step.summary }}</span>
      </li>
    </ul>

    <div v-if="ai.undoDraft.conflicts?.length" class="undo__conflicts">
      <strong>以下变更无法撤销</strong>
      <p v-for="(item, index) in ai.undoDraft.conflicts" :key="'conflict-' + index">
        <AppIcon name="alert-triangle" :size="11" />
        {{ item.message }}
      </p>
    </div>

    <div class="undo__actions">
      <button class="resource-button" type="button" :disabled="loading" @click="ai.undoDraft = null">取消</button>
      <button
        class="resource-button resource-button--primary"
        type="button"
        :disabled="loading || !ai.undoDraft.steps.length || ai.undoDraft.conflicts?.length"
        @click="ai.confirmUndo"
      >确认撤销</button>
    </div>
  </section>
</template>

<style scoped>
.undo {
  display: flex;
  flex-direction: column;
  gap: var(--space-8);
  padding: var(--space-12);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-10);
}

.undo__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.undo__title {
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-bold);
  color: var(--color-text-primary);
}

.undo__note {
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.undo__empty {
  font-size: var(--font-size-10);
  color: var(--color-text-secondary);
}

.undo__list {
  display: flex;
  flex-direction: column;
  margin: 0;
  padding: 0;
  list-style: none;
}

.undo__step {
  display: flex;
  align-items: center;
  gap: var(--space-7);
  padding: var(--space-7) 0;
  border-bottom: 1px solid var(--color-border);
  font-size: var(--font-size-10);
}

.undo__step:last-child {
  border-bottom: none;
}

.undo__type {
  flex-shrink: 0;
  padding: var(--space-2) var(--space-6);
  border-radius: var(--radius-4);
  background: var(--color-chip-neutral-bg);
  color: var(--color-text-muted);
}

.undo__summary {
  color: var(--color-text-primary);
  overflow-wrap: anywhere;
}

.undo__conflicts {
  padding: var(--space-8) var(--space-10);
  border-radius: var(--radius-8);
  background: var(--color-tag-amber-bg);
  font-size: var(--font-size-10);
  color: var(--color-tag-amber-text);
}

.undo__conflicts strong {
  display: block;
  margin-bottom: var(--space-4);
  font-weight: var(--font-weight-bold);
}

.undo__conflicts p {
  display: flex;
  align-items: center;
  gap: var(--space-4);
}

.undo__actions {
  display: flex;
  justify-content: flex-end;
  gap: var(--space-8);
}
</style>
