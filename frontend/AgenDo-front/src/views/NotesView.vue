<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useWorkspaceStore } from '@/stores/workspace'
import AppLayout from '@/components/layout/AppLayout.vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import ImportDateModal from '@/components/ImportDateModal.vue'
import { useCalendarStore } from '@/stores/calendar'
import NoteEditor from '@/components/notes/NoteEditor.vue'

const route = useRoute()
const router = useRouter()
const ws = useWorkspaceStore()
const calendar = useCalendarStore()
const arrangeEntry = ref(null)

const activeNote = computed(() => ws.notes.find((note) => note.id === route.params.id) || null)

const retryNotes = () => ws.loadNotes()

watch(
  () => [ws.notes.length, route.params.id],
  () => {
    if (!ws.notes.length) return
    if (!route.params.id || !ws.notes.some((note) => note.id === route.params.id)) {
      router.replace(`/notes/${ws.notes[0].id}`)
    }
  },
  { immediate: true },
)
</script>

<template>
  <AppLayout>
    <NoteEditor v-if="activeNote" :key="activeNote.id" :note="activeNote" @arrange="arrangeEntry = $event" />

    <div v-else class="placeholder">
      <span class="placeholder__icon">
        <AppIcon name="notebook-pen" :size="20" />
      </span>
      <template v-if="ws.notesError">
        <p class="placeholder__title">笔记读取失败</p>
        <p class="placeholder__hint">{{ ws.notesError }}</p>
        <button class="placeholder__retry" type="button" @click="retryNotes">重新读取</button>
      </template>
      <template v-else>
        <p class="placeholder__title">{{ ws.notesLoading ? '正在打开笔记…' : '还没有笔记' }}</p>
        <p class="placeholder__hint">{{ ws.notesLoading ? '正在读取你的备忘。' : '点击左侧加号新建第一篇笔记。' }}</p>
      </template>
    </div>
    <ImportDateModal :visible="!!arrangeEntry" :entry="arrangeEntry" @close="arrangeEntry = null" @saved="calendar.refreshAfterMutation" />
  </AppLayout>
</template>

<style scoped>
.placeholder {
  display: flex;
  flex: 1;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: var(--space-8);
  border: 1px dashed var(--color-border);
  border-radius: var(--radius-12);
  background: var(--color-bg-card);
}

.placeholder__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 44px;
  height: 44px;
  border-radius: var(--radius-12);
  background: var(--color-tag-purple-bg);
  color: var(--color-tag-purple-text);
}

.placeholder__title {
  font-size: var(--font-size-14);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-primary);
}

.placeholder__hint {
  font-size: var(--font-size-11);
  color: var(--color-text-muted);
}

.placeholder__retry {
  padding: var(--space-6) var(--space-12);
  border-radius: var(--radius-8);
  background: var(--color-view-switch-bg);
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  cursor: pointer;
}
</style>
