<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import AppIcon from '@/components/ui/AppIcon.vue'
import NoteBlock from './NoteBlock.vue'
import AssetPicker from '@/components/AssetPicker.vue'
import { useWorkspaceStore } from '@/stores/workspace'
import { useCalendarStore } from '@/stores/calendar'
import { deleteEntry } from '@/api/entries'
import { getEntry, getNote, saveNote } from '@/api'
import { assetContent, getReferenceTitle, removeAttachment } from '@/api/resources'

const props = defineProps({ note: { type: Object, required: true } })
const emit = defineEmits(['arrange'])
const ws = useWorkspaceStore()
const cal = useCalendarStore()
const router = useRouter()
const title = ref(props.note.title)
const body = ref([])
const names = ref({})
const related = ref([])
const autoSave = ref(true)
const outlineOpen = ref(true)
const addMenuOpen = ref(false)
const picker = ref(false)
const saving = ref(false)
const ready = ref(false)
const dirty = ref(false)
const stale = ref(false)
const error = ref('')
const activeIndex = ref(-1)
const authorName = computed(() => ws.user?.name || '')
const blockTypes = [
  ['PARAGRAPH', '文本', 'type'], ['LIST', '项目符号', 'list'],
  ['ORDERED', '编号列表', 'list'], ['CHECKLIST', '勾选清单', 'square-check'],
  ['ATTACHMENT', '附件', 'paperclip'],
]
const rowKeys = new WeakMap()
let revision
let editVersion = 0
let timer
let active = true

function key(object) {
  if (!rowKeys.has(object)) rowKeys.set(object, crypto.randomUUID())
  return rowKeys.get(object)
}
async function read() {
  const note = await getNote(props.note.id)
  if (!active) return
  revision = note.revision
  if (!ready.value || !dirty.value) {
    title.value = note.title
    body.value = note.body
  }
  stale.value = false
  ready.value = true
  const refs = await getEntry(props.note.id)
  if (!active) return
  related.value = refs.related_refs
  const assets = note.body.filter(node => node.type === 'ATTACHMENT')
  for (const node of assets) {
    names.value[node.assetId] = await getReferenceTitle({ type: 'ASSET', id: node.assetId }, '附件 ' + node.assetId)
  }
}
function changed() {
  dirty.value = true
  editVersion += 1
  clearTimeout(timer)
  if (autoSave.value && !stale.value) timer = setTimeout(save, 450)
}
async function save(keepalive = false) {
  if (!ready.value || saving.value || stale.value || !dirty.value) return
  clearTimeout(timer)
  const version = editVersion
  saving.value = true
  error.value = ''
  let saved = false
  try {
    // 标题只是本地展示样式，提交前剥离；同时转成纯数据，避免 mock 层克隆响应式对象失败
    const savedBody = JSON.parse(JSON.stringify(body.value.map(node => {
      if (!node.heading) return node
      const copy = { ...node }
      delete copy.heading
      return copy
    })))
    const result = await saveNote(props.note.id, { revision, title: title.value.trim() || '未命名笔记', body: savedBody, keepalive })
    revision = result.revision
    ws.updateNoteRevision({ id: props.note.id, revision, title: result.title })
    if (version === editVersion) dirty.value = false
    saved = true
  } catch (failure) {
    stale.value = failure.code === 'REVISION_CONFLICT'
    error.value = '保存失败，输入已保留。' + failure.message
  } finally {
    saving.value = false
    if (saved && active && dirty.value && autoSave.value) timer = setTimeout(save, 450)
  }
}
function toggleAutoSave() {
  autoSave.value = !autoSave.value
  if (autoSave.value) void save()
  else clearTimeout(timer)
}
function importTasks() {
  const tasks = body.value.filter(node => node.type === 'CHECKLIST').flatMap(node => node.items || [])
    .map(item => ({ title: item.runs.map(run => run.text).join('').trim(), checked: Boolean(item.checked) }))
    .filter(item => item.title)
  if (!tasks.length) {
    ws.showToast('当前笔记没有可导入的任务')
    return
  }
  ws.openListPicker({ noteId: props.note.id, noteTitle: props.note.title, tasks })
}
/** 顶部工具栏作用于最近聚焦的正文块 */
function focusBlock(index) {
  activeIndex.value = index
}
function activeNode() {
  const node = body.value[activeIndex.value]
  return node && node.type !== 'ATTACHMENT' ? node : null
}
function nodeItems(node) {
  if (node.type === 'PARAGRAPH') return [{ runs: node.runs || [] }]
  return node.items?.length ? node.items : [{ runs: [] }]
}
function asParagraphs(node, heading = false) {
  return nodeItems(node).map(item => ({
    type: 'PARAGRAPH',
    ...(heading ? { heading: true } : {}),
    runs: item.runs || [],
  }))
}
function swapBlock(replacement) {
  if (activeIndex.value < 0) return
  const nodes = Array.isArray(replacement) ? replacement : [replacement]
  body.value.splice(activeIndex.value, 1, ...nodes)
  changed()
}
function toolbarFormat(command) {
  const selection = window.getSelection()
  const field = document.activeElement?.closest?.('.block__input')
  // 未选中文字时选中整块再格式化，点击即可看到加粗 / 斜体效果
  if ((!selection || selection.isCollapsed) && field) {
    const range = document.createRange()
    range.selectNodeContents(field)
    selection.removeAllRanges()
    selection.addRange(range)
    document.execCommand('styleWithCSS', false, false)
    document.execCommand(command, false)
    selection.collapseToEnd()
    return
  }
  document.execCommand('styleWithCSS', false, false)
  document.execCommand(command, false)
}
function toggleHeading() {
  const node = activeNode()
  if (!node) return
  if (node.type === 'PARAGRAPH' && node.heading) {
    delete node.heading
    changed()
    return
  }
  swapBlock(asParagraphs(node, true))
}
function toggleList(ordered) {
  const node = activeNode()
  if (!node) return
  if (node.type === 'LIST' && Boolean(node.ordered) === ordered) {
    swapBlock(asParagraphs(node))
  } else {
    swapBlock({
      type: 'LIST',
      ordered,
      items: nodeItems(node).map(item => ({ runs: item.runs || [] })),
    })
  }
}
function toggleChecklist() {
  const node = activeNode()
  if (!node) return
  if (node.type === 'CHECKLIST') {
    swapBlock(asParagraphs(node))
  } else {
    swapBlock({
      type: 'CHECKLIST',
      items: nodeItems(node).map(item => ({ checked: Boolean(item.checked), runs: item.runs || [] })),
    })
  }
}
function add(kind, after = body.value.length - 1) {
  addMenuOpen.value = false
  if (kind === 'ATTACHMENT') { picker.value = true; return }
  const node = kind === 'PARAGRAPH' ? { type: kind, runs: [] }
    : kind === 'CHECKLIST' ? { type: kind, items: [{ checked: false, runs: [] }] }
      : { type: 'LIST', ordered: kind === 'ORDERED', items: [{ runs: [] }] }
  body.value.splice(after + 1, 0, node)
  changed()
}
function removeNode(index, item) {
  const node = body.value[index]
  if (item != null && node.items.length > 1) {
    node.items.splice(item, 1)
  } else {
    body.value.splice(index, 1)
    if (activeIndex.value === index) activeIndex.value = -1
    else if (activeIndex.value > index) activeIndex.value -= 1
  }
  changed()
}
function attach(asset) {
  picker.value = false
  if (body.value.some(node => node.assetId === asset.id)) return
  names.value[asset.id] = asset.displayName
  body.value.push({ type: 'ATTACHMENT', assetId: asset.id })
  changed()
}
async function unlink(index, assetId) {
  clearTimeout(timer)
  if (saving.value || stale.value) return
  const noteId = props.note.id.split(':')[1]
  const target = body.value[index]
  saving.value = true
  error.value = ''
  try {
    const result = await removeAttachment(noteId, assetId, revision)
    revision = result.revision
    // 等待后端期间用户可能新增/删除块，按引用定位而不是沿用旧下标
    const currentIndex = body.value.indexOf(target)
    if (currentIndex !== -1) body.value.splice(currentIndex, 1)
    ws.updateNoteRevision({ id: props.note.id, revision })
  } catch (failure) {
    stale.value = failure.code === 'REVISION_CONFLICT'
    error.value = failure.message
  } finally {
    saving.value = false
    if (dirty.value && autoSave.value && !stale.value) timer = setTimeout(save, 450)
  }
}
async function moveToRecycle() {
  if (saving.value || stale.value || !window.confirm('确定把这篇备忘移入回收箱？')) return
  clearTimeout(timer)
  saving.value = true
  try {
    await deleteEntry(props.note.id, revision)
    await ws.loadNotes()
    await router.push({ name: 'notes' })
    ws.showToast('已移入回收箱')
  } catch (failure) { error.value = failure.message } finally { saving.value = false }
}
async function reload() {
  try {
    await read()
    error.value = dirty.value ? '已读取最新修订。请核对当前草稿后再保存。' : ''
  } catch (failure) { error.value = failure.message }
}
function selectRelated(item) {
  if (item.type === 'note') return router.push({ name: 'note-detail', params: { id: item.id } })
  return cal.openEntry(item.id)
}
function flushSave(keepalive = false) {
  clearTimeout(timer)
  if (autoSave.value) void save(keepalive)
}
function pageHide() {
  flushSave(true)
}
function visibilityChanged() {
  if (document.visibilityState === 'hidden') flushSave()
}
onMounted(() => {
  window.addEventListener('pagehide', pageHide)
  document.addEventListener('visibilitychange', visibilityChanged)
  reload()
})
onBeforeUnmount(() => {
  active = false
  window.removeEventListener('pagehide', pageHide)
  document.removeEventListener('visibilitychange', visibilityChanged)
  flushSave()
})
</script>

<template>
  <section class="note">
    <header class="note__bar">
      <div class="note__crumb">
        <span class="note__crumb-root">备忘笔记</span>
        <AppIcon name="chevron-right" :size="12" class="note__crumb-sep" />
        <span class="note__crumb-name">{{ note.title }}</span>
        <span class="note__crumb-state">{{ !ready ? '正在读取' : saving ? '正在保存' : dirty ? '有未保存的更改' : '已保存' }}</span>
      </div>
      <div class="note__actions">
        <button class="note__autosave" type="button" :aria-pressed="autoSave" @click="toggleAutoSave">
          <span class="note__switch" :class="{ 'note__switch--on': autoSave }" aria-hidden="true"><span class="note__switch-thumb"></span></span>
          自动保存
        </button>
        <button class="note__action" type="button"><AppIcon name="share" :size="13" />分享</button>
        <button class="note__action" type="button" :disabled="!dirty || saving || stale" @click="save">保存</button>
        <button class="note__action" type="button" :disabled="!ready" @click="importTasks"><AppIcon name="square-check" :size="13" />导入待办</button>
        <button class="note__action" type="button" @click="emit('arrange', note)"><AppIcon name="import" :size="13" />安排到日历</button>
        <button class="note__action" type="button"><AppIcon name="history" :size="13" />版本记录</button>
        <button class="note__icon" type="button" aria-label="更多操作"><AppIcon name="ellipsis" :size="17" /></button>
        <button class="note__icon" type="button" aria-label="下载笔记"><AppIcon name="import" :size="15" /></button>
        <button class="note__icon" type="button" title="移入回收箱" aria-label="移入回收箱" :disabled="saving || !ready" @click="moveToRecycle"><AppIcon name="trash" :size="15" /></button>
      </div>
    </header>

    <div class="note__body">
      <aside v-if="outlineOpen" class="outline">
        <header class="outline__head">
          <span class="outline__heading">大纲</span>
          <button class="outline__toggle" type="button" aria-label="收起关联条目" @click="outlineOpen = false"><AppIcon name="panel-left-close" :size="13" /></button>
        </header>
        <p v-if="related.length" class="outline__label">关联条目</p>
        <ul v-if="related.length" class="outline__related">
          <li v-for="item in related" :key="item.id">
            <button class="outline__item outline__item--related" type="button" @click="selectRelated(item)">{{ item.title }}</button>
          </li>
        </ul>
      </aside>
      <button v-else class="note__outline-open" type="button" aria-label="展开关联条目" @click="outlineOpen = true"><AppIcon name="panel-left-open" :size="13" /></button>
      <div class="note__scroll">
        <article class="doc">
          <div class="doc__heading">
            <input v-model="title" class="doc__title" type="text" aria-label="笔记标题" maxlength="200" :disabled="!ready"
              @input="changed" @blur="autoSave && save()" @keyup.enter="$event.target.blur()" />
            <div class="doc__meta"><span class="doc__author"><span class="doc__avatar">{{ authorName.slice(0, 1) }}</span>{{ authorName }}</span></div>
          </div>
          <div class="doc__toolbar" role="toolbar" aria-label="文本格式">
            <button type="button" class="doc__tool" title="加粗" aria-label="加粗" @mousedown.prevent @click="toolbarFormat('bold')"><AppIcon name="bold" :size="14" /></button>
            <button type="button" class="doc__tool" title="斜体" aria-label="斜体" @mousedown.prevent @click="toolbarFormat('italic')"><AppIcon name="italic" :size="14" /></button>
            <span class="doc__tool-sep" aria-hidden="true"></span>
            <button type="button" class="doc__tool doc__tool--text" :class="{ 'doc__tool--on': activeNode()?.heading }" @mousedown.prevent @click="toggleHeading">标题</button>
            <button type="button" class="doc__tool" title="无序列表" aria-label="无序列表" :class="{ 'doc__tool--on': activeNode()?.type === 'LIST' && !activeNode()?.ordered }" @mousedown.prevent @click="toggleList(false)"><AppIcon name="list" :size="14" /></button>
            <button type="button" class="doc__tool doc__tool--text" title="有序列表" aria-label="有序列表" :class="{ 'doc__tool--on': activeNode()?.type === 'LIST' && activeNode()?.ordered }" @mousedown.prevent @click="toggleList(true)">1.</button>
            <button type="button" class="doc__tool" title="待办清单" aria-label="待办清单" :class="{ 'doc__tool--on': activeNode()?.type === 'CHECKLIST' }" @mousedown.prevent @click="toggleChecklist"><AppIcon name="square-check" :size="14" /></button>
          </div>
          <p v-if="error" role="status">{{ error }} <button v-if="stale || !ready" type="button" class="note__action" @click="reload">重新读取</button></p>
          <div class="doc__blocks">
            <template v-for="(node, index) in body" :key="key(node)">
              <NoteBlock v-if="node.type === 'PARAGRAPH'" :block="node" @update="node.runs = $event; changed()" @add-after="add('PARAGRAPH', index)" @remove="removeNode(index)" @focus="focusBlock(index)" />
              <div v-else-if="node.type === 'ATTACHMENT'" class="doc__attachment">
                <AppIcon name="paperclip" :size="14" />
                <a :href="assetContent(node.assetId)" target="_blank" rel="noopener">{{ names[node.assetId] || '附件' }}</a>
                <button class="note__action" type="button" :disabled="saving || stale" @click="unlink(index, node.assetId)">解除引用</button>
              </div>
              <div v-else>
                <NoteBlock v-for="(item, itemIndex) in node.items" :key="key(item)"
                  :block="{ ...item, bullet: node.type === 'LIST' && (node.ordered ? itemIndex + 1 : true) }"
                  @update="item.runs = $event; changed()" @toggle="item.checked = !item.checked; changed()"
                  @add-after="node.items.splice(itemIndex + 1, 0, node.type === 'CHECKLIST' ? { runs: [], checked: false } : { runs: [] }); changed()"
                  @remove="removeNode(index, itemIndex)" @focus="focusBlock(index)" />
              </div>
            </template>
          </div>

          <div class="doc__add">
            <button class="doc__add-button" type="button" :disabled="!ready" @click="addMenuOpen = !addMenuOpen"><AppIcon name="plus" :size="13" />添加块</button>
            <div v-if="addMenuOpen" class="doc__add-menu">
              <button v-for="[kind, label, icon] in blockTypes" :key="kind" class="doc__add-option" type="button" @click="add(kind)"><AppIcon :name="icon" :size="13" />{{ label }}</button>
            </div>
          </div>
        </article>
      </div>
    </div>
    <AssetPicker v-if="picker" @close="picker = false" @select="attach" />
  </section>
</template>

<style scoped>
.doc__attachment { display: flex; align-items: center; gap: var(--space-8); } @media (max-width: 600px) { .note__bar { height: auto; min-height: 52px; flex-wrap: wrap; padding-block: var(--space-8); } .note__actions { flex-wrap: wrap; } }
.note {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
  border: 1px solid var(--color-border);
  border-radius: var(--radius-12);
  background: var(--color-bg-card);
}

.note__bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-shrink: 0;
  gap: var(--space-16);
  height: 52px;
  padding: 0 var(--space-20);
  border-bottom: 1px solid var(--color-border);
}

.note__crumb {
  display: flex;
  align-items: center;
  gap: var(--space-7);
  min-width: 0;
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.note__crumb-root {
  flex-shrink: 0;
}

.note__crumb-sep {
  flex-shrink: 0;
  color: var(--color-text-muted);
}

.note__crumb-name {
  overflow: hidden;
  font-weight: var(--font-weight-medium);
  color: var(--color-text-primary);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.note__crumb-state {
  flex-shrink: 0;
  padding: var(--space-2) var(--space-6);
  border-radius: var(--radius-4);
  background: var(--color-tag-blue-bg);
  font-size: var(--font-size-10);
  color: var(--color-tag-blue-text);
}

.note__actions {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  gap: var(--space-8);
}

.note__autosave {
  display: flex;
  align-items: center;
  gap: var(--space-6);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.note__switch {
  position: relative;
  display: inline-flex;
  align-items: center;
  width: 28px;
  height: 16px;
  padding: 2px;
  border-radius: var(--radius-full);
  background: #d7dee8;
  transition: background 0.15s ease;
}

.note__switch--on {
  background: var(--color-brand);
}

.note__switch-thumb {
  width: 12px;
  height: 12px;
  border-radius: var(--radius-full);
  background: var(--color-bg-card);
  transition: transform 0.15s ease;
}

.note__switch--on .note__switch-thumb {
  transform: translateX(12px);
}

.note__action {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  height: 28px;
  padding: 0 var(--space-10);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-7);
  background: var(--color-bg-card);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.note__action:hover {
  border-color: var(--color-border-selected);
  color: var(--color-brand);
}

.note__action--active {
  border-color: var(--color-border-selected);
  color: var(--color-brand);
}

.note__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  border-radius: var(--radius-7);
  color: var(--color-text-secondary);
}

.note__icon:hover {
  background: var(--color-bg-page);
}

.note__body {
  position: relative;
  display: flex;
  flex: 1;
  min-height: 0;
}

.outline {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  width: 200px;
  flex-shrink: 0;
  padding: var(--space-16) var(--space-10) var(--space-24);
  border-right: 1px solid var(--color-border);
  overflow-y: auto;
}

.outline__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 var(--space-8) var(--space-6);
}

.outline__heading {
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.outline__toggle {
  display: flex;
  color: var(--color-text-muted);
}

.outline__toggle:hover {
  color: var(--color-text-secondary);
}

.outline__list,
.outline__related {
  display: flex;
  flex-direction: column;
  gap: var(--space-1);
}

.outline__item {
  display: flex;
  align-items: center;
  gap: var(--space-5);
  width: 100%;
  padding: var(--space-5) var(--space-8);
  overflow: hidden;
  border-radius: var(--radius-5);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  text-align: left;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.outline__item:hover {
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}

.outline__item--related span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.outline__label {
  padding: var(--space-12) var(--space-8) var(--space-4);
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.outline__tags {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-5);
  padding: 0 var(--space-8);
}

.outline__tag {
  padding: var(--space-3) var(--space-7);
  border-radius: var(--radius-4);
  font-size: var(--font-size-10);
}

.note__outline-open {
  position: absolute;
  left: var(--space-6);
  top: var(--space-16);
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: var(--radius-5);
  color: var(--color-text-muted);
}

.note__outline-open:hover {
  background: var(--color-bg-page);
}

.note__scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: var(--space-28) var(--space-24) var(--space-48);
}

.doc {
  max-width: 760px;
}

.doc__heading {
  display: flex;
  align-items: flex-start;
  gap: var(--space-16);
}

.doc__title {
  flex: 1;
  min-width: 0;
  font-size: var(--font-size-26);
  font-weight: var(--font-weight-bold);
  line-height: 1.35;
  color: var(--color-text-primary);
}

.doc__title::placeholder {
  color: var(--color-text-muted);
}

.doc__meta {
  display: flex;
  align-items: center;
  flex-shrink: 0;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: var(--space-6);
  padding-top: var(--space-8);
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.doc__tag {
  padding: var(--space-3) var(--space-7);
  border-radius: var(--radius-4);
  font-size: var(--font-size-10);
}

.doc__meta-text {
  font-size: var(--font-size-10);
  color: var(--color-text-muted);
}

.doc__dot {
  width: 3px;
  height: 3px;
  border-radius: var(--radius-full);
  background: var(--color-text-muted);
}

.doc__author {
  display: flex;
  align-items: center;
  gap: var(--space-4);
  font-size: var(--font-size-10);
  color: var(--color-text-secondary);
}

.doc__avatar {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 18px;
  height: 18px;
  border-radius: var(--radius-full);
  background: var(--color-brand-navy);
  font-size: 10px;
  color: var(--color-text-inverse);
}

.doc__blocks {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  margin-top: var(--space-20);
}

.doc__toolbar {
  position: sticky;
  top: 0;
  z-index: 3;
  display: flex;
  align-items: center;
  gap: var(--space-2);
  margin-top: var(--space-16);
  padding: var(--space-4);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-8);
  background: var(--color-bg-card);
}

.doc__tool {
  display: flex;
  align-items: center;
  justify-content: center;
  min-width: 28px;
  height: 28px;
  padding: 0 var(--space-6);
  border-radius: var(--radius-6);
  font-size: var(--font-size-12);
  color: var(--color-text-secondary);
}

.doc__tool:hover {
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}

.doc__tool--on {
  background: var(--color-nav-active-bg);
  color: var(--color-brand);
}

.doc__tool--text {
  font-weight: var(--font-weight-medium);
}

.doc__tool-sep {
  width: 1px;
  height: 18px;
  margin: 0 var(--space-4);
  background: var(--color-border);
}

.doc__add {
  position: relative;
  margin-top: var(--space-12);
  opacity: 0;
  transition: opacity 0.15s ease;
}

.doc:hover .doc__add {
  opacity: 1;
}

.doc__add-button {
  display: flex;
  align-items: center;
  gap: var(--space-6);
  height: 30px;
  padding: 0 var(--space-10);
  border-radius: var(--radius-7);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.doc__add-button:hover {
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}

.doc__add-menu {
  position: absolute;
  top: 34px;
  left: 0;
  z-index: 5;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-2);
  width: 220px;
  padding: var(--space-6);
  border: 1px solid var(--color-border);
  border-radius: var(--radius-10);
  background: var(--color-bg-card);
  box-shadow: var(--shadow-hover);
}

.doc__add-option {
  display: flex;
  align-items: center;
  gap: var(--space-7);
  height: 32px;
  padding: 0 var(--space-9);
  border-radius: var(--radius-7);
  font-size: var(--font-size-12);
  color: var(--color-text-secondary);
}

.doc__add-option:hover {
  background: var(--color-bg-page);
  color: var(--color-text-primary);
}
</style>
