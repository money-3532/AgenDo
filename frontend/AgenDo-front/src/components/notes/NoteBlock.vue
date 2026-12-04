<script setup>
import { onMounted, ref, watch } from 'vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import { noteLink, parseRuns, renderRuns } from '@/utils/note-runs'

const props = defineProps({ block: { type: Object, required: true }, disabled: Boolean })
const emit = defineEmits(['update', 'toggle', 'add-after', 'remove'])
const field = ref(null)
const link = ref('')
const linkOpen = ref(false)
const linkError = ref('')
let selection

function refresh() {
  if (field.value && document.activeElement !== field.value) renderRuns(field.value, props.block.runs)
}
onMounted(refresh)
watch(() => props.block.runs, refresh, { flush: 'post' })

function update() {
  emit('update', parseRuns(field.value))
}
function format(command, value) {
  field.value.focus()
  document.execCommand('styleWithCSS', false, false)
  document.execCommand(command, false, value)
  update()
}
function openLink() {
  const current = window.getSelection()
  selection = current?.rangeCount && field.value.contains(current.anchorNode) && field.value.contains(current.focusNode) ? current.getRangeAt(0).cloneRange() : null
  link.value = ''
  linkError.value = selection && !selection.collapsed ? '' : '请先选中需要添加链接的文字。'
  linkOpen.value = true
}
function addLink() {
  const url = noteLink(link.value)
  if (!url) { linkError.value = '请输入有效的网页链接'; return }
  if (!selection || selection.collapsed) return
  field.value.focus()
  const ranges = window.getSelection()
  ranges.removeAllRanges()
  ranges.addRange(selection)
  format('createLink', url)
  linkOpen.value = false
}
function openSavedLink(event) {
  const url = noteLink(event.target.closest('a')?.getAttribute('href'))
  if (url) window.open(url, '_blank', 'noopener')
}
function paste(event) {
  document.execCommand('insertText', false, event.clipboardData.getData('text/plain'))
  update()
}
</script>

<template>
  <div class="block" :class="{ 'block--checked': block.checked }">
    <div class="block__rail">
      <button class="block__rail-button" type="button" aria-label="在下方插入块" :disabled="disabled" @click="$emit('add-after')"><AppIcon name="plus" :size="12" /></button>
      <button class="block__rail-button" type="button" aria-label="删除块" :disabled="disabled" @click="$emit('remove')"><AppIcon name="trash" :size="12" /></button>
    </div>
    <div class="block__body">
      <button v-if="block.checked !== undefined" class="block__check" :class="{ 'block__check--on': block.checked }"
        type="button" :aria-label="block.checked ? '标记为未完成' : '标记为已完成'" :disabled="disabled" @click="$emit('toggle')">
        <AppIcon v-if="block.checked" name="check" :size="10" />
      </button>
      <span v-if="block.bullet === true" class="block__bullet"></span>
      <span v-else-if="block.bullet">{{ block.bullet }}.</span>
      <div class="block__editor">
        <div ref="field" class="block__input" :contenteditable="!disabled" role="textbox" aria-label="备忘正文" aria-multiline="true"
          @input="update" @paste.prevent="paste" @drop.prevent @click.ctrl.prevent="openSavedLink"></div>
        <div class="block__format" role="toolbar" aria-label="正文格式">
          <button type="button" aria-label="粗体" :disabled="disabled" @mousedown.prevent @click="format('bold')"><AppIcon name="bold" :size="13" /></button>
          <button type="button" aria-label="斜体" :disabled="disabled" @mousedown.prevent @click="format('italic')"><AppIcon name="italic" :size="13" /></button>
          <button type="button" :disabled="disabled" @mousedown.prevent @click="openLink">链接</button>
          <button type="button" :disabled="disabled" @mousedown.prevent @click="format('unlink')">移除链接</button>
        </div>
        <form v-if="linkOpen" class="block__format" @submit.prevent="addLink">
          <input v-model="link" aria-label="链接地址" type="url" />
          <button type="submit" :disabled="!selection || selection.collapsed">应用</button>
          <button type="button" @click="linkOpen = false">取消</button>
          <span v-if="linkError" role="alert">{{ linkError }}</span>
        </form>
      </div>
    </div>
  </div>
</template>

<style scoped>
.block__editor { flex: 1; min-width: 0; } .block__input { min-height: 1.75em; white-space: pre-wrap; overflow-wrap: anywhere; } .block__input :deep(a) { color: var(--color-brand); text-decoration: underline; } .block__format { display: flex; gap: var(--space-8); flex-wrap: wrap; margin-top: var(--space-4); font-size: var(--font-size-11); color: var(--color-text-secondary); } .block__format { opacity: 0; } .block:hover .block__format, .block:focus-within .block__format { opacity: 1; } .block__format input { border: 1px solid var(--color-border-input); background: var(--color-bg-input); color: var(--color-text-primary); }
.block {
  position: relative;
  display: flex;
  gap: var(--space-4);
  padding: var(--space-2) 0;
  border-radius: var(--radius-6);
}

.block:hover {
  background: var(--color-bg-page);
}

.block__rail {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  flex-shrink: 0;
  padding-top: var(--space-5);
  opacity: 0;
  transition: opacity 0.15s ease;
}

.block:hover .block__rail {
  opacity: 1;
}

.block__rail-button {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: var(--radius-4);
  color: var(--color-text-muted);
}

.block__rail-button:hover {
  background: var(--color-bg-card);
  color: var(--color-text-secondary);
}

.block__body {
  display: flex;
  flex: 1;
  align-items: flex-start;
  gap: var(--space-8);
  min-width: 0;
  padding: var(--space-4) var(--space-8) var(--space-4) 0;
}

.block__input {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  font-family: inherit;
  font-size: var(--font-size-13);
  line-height: 1.75;
  color: var(--color-text-primary);
  resize: none;
}

.block__input::placeholder {
  color: var(--color-text-muted);
}

.block__input--heading {
  font-size: var(--font-size-18);
  font-weight: var(--font-weight-bold);
  line-height: 1.5;
}

.block__input--quote {
  padding-left: var(--space-12);
  border-left: 2px solid var(--color-border-today);
  color: var(--color-text-secondary);
  font-style: normal;
}

.block__input--bullet {
  padding-left: var(--space-14);
}

.block__bullet {
  width: 4px;
  height: 4px;
  flex-shrink: 0;
  margin-top: 11px;
  border-radius: var(--radius-full);
  background: var(--color-text-secondary);
}

.block__divider {
  display: block;
  width: 100%;
  height: 1px;
  margin: var(--space-8) 0;
  background: var(--color-border);
}

.block__check {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 15px;
  height: 15px;
  flex-shrink: 0;
  margin-top: 6px;
  border: 1px solid var(--color-tag-amber-text);
  border-radius: var(--radius-4);
  color: var(--color-text-inverse);
}

.block__check--on {
  border-color: var(--color-brand);
  background: var(--color-brand);
}

.block__input--todo {
  color: var(--color-text-primary);
}

.block--checked .block__input--todo {
  color: var(--color-text-muted);
  text-decoration: line-through;
}

.block__import {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  flex-shrink: 0;
  height: 22px;
  margin-top: 2px;
  padding: 0 var(--space-8);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-6);
  background: var(--color-bg-card);
  font-size: var(--font-size-10);
  color: var(--color-text-secondary);
  opacity: 0.6;
  transition: opacity 0.15s ease;
}

.block:hover .block__import {
  opacity: 1;
}

.block__import:hover {
  border-color: var(--color-border-selected);
  color: var(--color-brand);
}
</style>
