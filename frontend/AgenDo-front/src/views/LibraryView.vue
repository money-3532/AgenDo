<script setup>
import { onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import AppLayout from '@/components/layout/AppLayout.vue'
import AppIcon from '@/components/ui/AppIcon.vue'
import AppModal from '@/components/ui/AppModal.vue'
import AssetPreview from '@/components/asset/AssetPreview.vue'
import { searchEntries } from '@/api'
import { useWorkspaceStore } from '@/stores/workspace'
import {
  assetContent, createAssetRelation, getAsset, getAssetReferences, getReferenceTitle,
  listLibrary, recycleAsset, removeAssetReference, saveFile, updateAsset,
} from '@/api/resources'

const route = useRoute()
const router = useRouter()
const ws = useWorkspaceStore()
const q = ref('')
const assets = ref([])
const selected = ref(null)
const references = ref([])
const targets = ref([])
const queryTarget = ref('')
const form = ref({})
const fileInput = ref(null)
const hasFile = ref(false)
const fileName = ref('')
const busy = ref(false)
const error = ref('')
const previewAsset = ref(null)
let intent

async function run(task) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await task() } catch (failure) { error.value = failure.message } finally { busy.value = false }
}
async function load() {
  assets.value = await listLibrary(q.value.trim())
}
async function readReferences(id) {
  const items = await getAssetReferences(id)
  references.value = await Promise.all(items.map(async item => ({
    ...item, title: await getReferenceTitle(item.ref),
  })))
}
async function open(id) {
  const asset = await getAsset(id)
  selected.value = asset
  form.value = {
    displayName: asset.displayName, purpose: asset.purpose || '',
    keywords: (asset.keywords || []).join('，'), inLibrary: asset.inLibrary,
  }
  references.value = []
  targets.value = []
  queryTarget.value = ''
  await readReferences(id)
}

/** 地址栏驱动详情：点「详情」只改路由，数据加载交给 watch 统一处理 */
function openDetail(id) {
  router.push({ name: 'library-file', params: { id } })
}

function closeDetail() {
  if (busy.value) return
  selected.value = null
  if (route.params.id) router.replace({ name: 'library' })
}
function openPreview(asset) {
  previewAsset.value = asset
}
function closePreview() {
  previewAsset.value = null
}

/** 从路由打开详情；地址无效时回退到列表，避免停留在失效的详情路由 */
async function openOrFallback(id) {
  busy.value = true
  error.value = ''
  try {
    await open(id)
  } catch (failure) {
    error.value = failure.message
    selected.value = null
    if (route.params.id === id) await router.replace({ name: 'library' })
  } finally {
    busy.value = false
  }
}
function referenceIcon(ref) {
  const icons = { TODO: 'square-check', NOTE: 'file-text', CALENDAR_EVENT: 'calendar', CALENDAR_SERIES: 'calendar', ASSET: 'paperclip' }
  return icons[ref?.type] || 'link'
}
function selectFile(event) {
  intent = event.target.files[0] ? { file: event.target.files[0] } : undefined
  hasFile.value = !!intent
  fileName.value = intent ? intent.file.name : ''
}
function upload() {
  return run(async () => {
    await saveFile(intent, true)
    intent = undefined
    hasFile.value = false
    fileName.value = ''
    fileInput.value.value = ''
    await load()
    // 保存成功后不再自动打开文件详情，仅提示已保存
    ws.showToast('已保存')
  })
}
function saveMetadata() {
  return run(async () => {
    const id = selected.value.id
    await updateAsset(id, {
      ...form.value, revision: selected.value.revision, purpose: form.value.purpose.trim() || null,
      keywords: [...new Set(form.value.keywords.split(/[,，]/).map(value => value.trim()).filter(Boolean))],
    })
    await load()
    await open(id)
    ws.showToast('已保存')
  })
}
function remove() {
  return run(async () => {
    try { await recycleAsset(selected.value) } catch (failure) {
      await readReferences(selected.value.id)
      if (failure.code === 'ASSET_IN_USE') throw new Error('文件仍被引用。请在下方解除相关引用后再移入回收箱。', { cause: failure })
      throw failure
    }
    selected.value = null
    await load()
    // 文件已移入回收箱，避免地址栏停留在失效的文件详情路由
    if (route.params.id) await router.replace({ name: 'library' })
    ws.showToast('已移入回收箱，可在回收箱的「文件」分类恢复')
  })
}
onMounted(async () => {
  await run(load)
  if (route.params.id) await openOrFallback(route.params.id)
})
watch(() => route.params.id, (id, oldId) => {
  if (id === oldId) return
  if (id) { void openOrFallback(id); return }
  // 离开文件详情路由时关闭弹窗，避免列表页残留详情浮层
  selected.value = null
})
</script>

<template>
  <AppLayout>
    <section class="resource-panel">
      <div class="library-head">
        <form class="library-search" @submit.prevent="run(load)">
          <AppIcon class="library-search__icon" name="search" :size="14" />
          <input v-model="q" type="search" aria-label="搜索资料库" placeholder="名称、用途或关键词" maxlength="200" />
          <button class="library-search__submit" :disabled="busy">查找</button>
        </form>
        <div class="library-upload">
          <label class="library-upload__pick">
            <AppIcon name="file-up" :size="13" />
            <span>选择文件</span>
            <input ref="fileInput" type="file" accept=".pdf,.docx,.png,.jpg,.jpeg" :disabled="busy" @change="selectFile" />
          </label>
          <span class="library-upload__name" :class="{ 'library-upload__name--empty': !fileName }">
            {{ fileName || '支持 PDF、Word、PNG、JPG' }}
          </span>
          <button class="library-upload__save" type="button" :disabled="!hasFile || busy" @click="upload">保存到资料库</button>
        </div>
      </div>
      <p v-if="error && !selected" role="alert">{{ error }}</p>
      <p v-else-if="!assets.length && !busy">没有匹配的文件</p>
      <ul class="resource-list">
        <li v-for="asset in assets" :key="asset.id">
          <a href="#" @click.prevent="openPreview(asset)">{{ asset.displayName }}</a>
          <button class="resource-button" type="button" :disabled="busy" @click="openDetail(asset.id)">详情</button>
          <a :href="assetContent(asset.id, true)">下载</a>
        </li>
      </ul>
    </section>
    <AppModal v-if="selected" title="文件详情" width="460px" @close="closeDetail">
      <p v-if="error" class="asset-alert" role="alert">{{ error }}</p>

      <form id="asset-form" class="asset-form" @submit.prevent="saveMetadata">
        <label class="asset-field">
          <span class="asset-field__label">文件名称</span>
          <input v-model="form.displayName" required maxlength="255" />
        </label>
        <label class="asset-field">
          <span class="asset-field__label">用途</span>
          <input v-model="form.purpose" maxlength="500" placeholder="这份文件用在哪里" />
        </label>
        <label class="asset-field">
          <span class="asset-field__label">关键词</span>
          <input v-model="form.keywords" placeholder="用逗号分隔" />
        </label>
        <label class="asset-check">
          <input v-model="form.inLibrary" type="checkbox" />
          <span>加入资料库</span>
        </label>
      </form>

      <div class="asset-actions">
        <button class="asset-btn" type="button" @click="openPreview(selected)">
          <AppIcon name="arrow-up-right" :size="12" /> 打开
        </button>
        <a class="asset-btn" :href="assetContent(selected.id, true)">
          <AppIcon name="import" :size="12" /> 下载
        </a>
        <button class="asset-btn asset-btn--danger" type="button" :disabled="busy" @click="remove">
          <AppIcon name="trash" :size="12" /> 移入回收箱
        </button>
      </div>

      <section class="asset-block">
        <div class="asset-block__head">
          <span>文件引用</span>
          <span v-if="references.length" class="asset-block__count">{{ references.length }}</span>
        </div>
        <ul v-if="references.length" class="asset-rows">
          <li v-for="item in references" :key="item.relationId ?? item.ref.id" class="asset-row">
            <span class="asset-row__icon"><AppIcon :name="referenceIcon(item.ref)" :size="11" /></span>
            <span class="asset-row__title">{{ item.title }}<em v-if="item.inRecycleBin"> · 回收箱</em></span>
            <button class="asset-chip" type="button" :disabled="busy"
              @click="run(async () => { await removeAssetReference(selected.id, item); await readReferences(selected.id) })">解除引用</button>
          </li>
        </ul>
        <p v-else class="asset-hint">还没有被待办、日程或备忘引用</p>
      </section>

      <section class="asset-block">
        <div class="asset-block__head"><span>关联事项</span></div>
        <form class="asset-search" @submit.prevent="run(async () => { targets = await searchEntries(queryTarget.trim()) })">
          <AppIcon class="asset-search__icon" name="search" :size="13" />
          <input v-model="queryTarget" type="search" aria-label="搜索要关联的事项" placeholder="搜索待办、日程或备忘" maxlength="200" required />
          <button class="asset-search__submit" :disabled="busy">搜索事项</button>
        </form>
        <ul v-if="targets.length" class="asset-rows">
          <li v-for="item in targets" :key="item.id" class="asset-row">
            <span class="asset-row__icon"><AppIcon :name="referenceIcon(item.ref)" :size="11" /></span>
            <span class="asset-row__title">{{ item.title }}</span>
            <button class="asset-chip asset-chip--brand" type="button" :disabled="busy"
              @click="run(async () => { await createAssetRelation(selected.id, item.ref); await readReferences(selected.id); targets = [] })">关联</button>
          </li>
        </ul>
        <p v-else class="asset-hint">搜索后可将这份文件关联到对应事项</p>
      </section>

      <template #footer>
        <button class="asset-btn" type="button" :disabled="busy" @click="closeDetail">关闭</button>
        <button class="asset-btn asset-btn--primary" type="submit" form="asset-form" :disabled="busy">保存更改</button>
      </template>
    </AppModal>
    <AssetPreview :asset="previewAsset" @close="closePreview" />
  </AppLayout>
</template>

<style src="@/styles/resource-panel.css"></style>

<style scoped>
.library-head {
  display: flex;
  flex-direction: column;
  gap: var(--space-10);
  padding-bottom: var(--space-16);
  margin-bottom: var(--space-8);
  border-bottom: 1px solid var(--color-border);
}

.library-search {
  display: flex;
  align-items: center;
  gap: var(--space-8);
  height: 38px;
  padding: 0 var(--space-6) 0 var(--space-12);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-10);
  background: var(--color-bg-input);
  transition: border-color 0.15s, background 0.15s;
}

.library-search:focus-within {
  border-color: var(--color-brand);
  background: var(--color-bg-card);
}

.library-search__icon {
  flex-shrink: 0;
  color: var(--color-text-muted);
}

.library-search input {
  flex: 1;
  min-width: 0;
  height: 100%;
  border: 0;
  background: transparent;
  font-size: var(--font-size-12);
  color: var(--color-text-primary);
}

.library-search input::placeholder {
  color: var(--color-text-muted);
}

.library-search input:focus {
  outline: none;
}

.library-search__submit {
  height: 26px;
  padding: 0 var(--space-14);
  border-radius: var(--radius-7);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-ai-button-text);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.library-search__submit:hover:not(:disabled) {
  background: var(--color-brand);
  color: var(--color-text-inverse);
}

.library-search__submit:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.library-upload {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-10);
  padding: var(--space-8) var(--space-10);
  border: 1px dashed var(--color-border-input);
  border-radius: var(--radius-10);
}

.library-upload__pick {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: var(--space-6);
  height: 28px;
  padding: 0 var(--space-12);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-7);
  background: var(--color-bg-card);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: border-color 0.15s, color 0.15s, background 0.15s;
}

.library-upload__pick:hover {
  border-color: var(--color-brand);
  background: var(--color-bg-input);
  color: var(--color-brand);
}

.library-upload__pick input {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  opacity: 0;
  cursor: pointer;
}

.library-upload__name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.library-upload__name--empty {
  color: var(--color-text-muted);
}

.library-upload__save {
  height: 30px;
  flex-shrink: 0;
  padding: 0 var(--space-16);
  border-radius: var(--radius-7);
  background: var(--color-brand);
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
  cursor: pointer;
  transition: background 0.15s;
}

.library-upload__save:hover:not(:disabled) {
  background: var(--color-brand-hover);
}

.library-upload__save:disabled {
  cursor: not-allowed;
  opacity: 0.5;
}

.asset-alert {
  margin: 0;
  padding: var(--space-8) var(--space-12);
  border: 1px solid var(--color-border);
  border-left: 3px solid var(--color-danger-text);
  border-radius: var(--radius-8);
  background: var(--color-bg-input);
  font-size: var(--font-size-11);
  color: var(--color-danger-text);
}

.asset-form {
  display: flex;
  flex-direction: column;
  gap: var(--space-10);
}

.asset-field {
  display: grid;
  grid-template-columns: 56px 1fr;
  align-items: center;
  gap: var(--space-12);
}

.asset-field__label {
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
}

.asset-field input {
  width: 100%;
  height: 32px;
  padding: 0 var(--space-10);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-7);
  background: var(--color-bg-input);
  font-size: var(--font-size-12);
  color: var(--color-text-primary);
  transition: border-color 0.15s, background 0.15s;
}

.asset-field input::placeholder {
  color: var(--color-text-muted);
}

.asset-field input:hover {
  border-color: var(--color-border-selected);
}

.asset-field input:focus {
  outline: none;
  border-color: var(--color-brand);
  background: var(--color-bg-card);
}

.asset-check {
  display: inline-flex;
  align-items: center;
  gap: var(--space-6);
  padding-left: calc(56px + var(--space-12));
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  cursor: pointer;
}

.asset-check input {
  width: 14px;
  height: 14px;
  accent-color: var(--color-brand);
  cursor: pointer;
}

.asset-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--space-8);
  padding-top: var(--space-12);
  border-top: 1px solid var(--color-border);
}

.asset-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: var(--space-6);
  height: 30px;
  padding: 0 var(--space-12);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-7);
  background: var(--color-bg-card);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}

.asset-btn:hover:not(:disabled) {
  border-color: var(--color-brand);
  background: var(--color-bg-input);
  color: var(--color-brand);
}

.asset-btn:disabled {
  cursor: not-allowed;
  opacity: 0.5;
}

.asset-btn--danger {
  color: var(--color-danger-text);
}

.asset-btn--danger:hover:not(:disabled) {
  border-color: var(--color-danger-text);
  background: var(--color-bg-input);
  color: var(--color-danger-text);
}

.asset-btn--primary {
  border-color: transparent;
  background: var(--color-brand);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-inverse);
}

.asset-btn--primary:hover:not(:disabled) {
  border-color: transparent;
  background: var(--color-brand-hover);
  color: var(--color-text-inverse);
}

.asset-block {
  display: flex;
  flex-direction: column;
  gap: var(--space-8);
  padding-top: var(--space-12);
  border-top: 1px solid var(--color-border);
}

.asset-block__head {
  display: flex;
  align-items: center;
  gap: var(--space-6);
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-secondary);
}

.asset-block__count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 18px;
  height: 18px;
  padding: 0 var(--space-5);
  border-radius: var(--radius-full);
  background: var(--color-chip-neutral-bg);
  font-size: var(--font-size-10);
  color: var(--color-text-secondary);
}

.asset-rows {
  display: flex;
  flex-direction: column;
  gap: var(--space-4);
  margin: 0;
  padding: 0;
  list-style: none;
}

.asset-row {
  display: flex;
  align-items: center;
  gap: var(--space-8);
  padding: var(--space-6) var(--space-8);
  border-radius: var(--radius-8);
  background: var(--color-bg-page);
}

.asset-row__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  flex-shrink: 0;
  border-radius: var(--radius-5);
  background: var(--color-bg-card);
  color: var(--color-text-secondary);
}

.asset-row__title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  font-size: var(--font-size-11);
  color: var(--color-text-primary);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.asset-row__title em {
  font-style: normal;
  color: var(--color-text-muted);
}

.asset-chip {
  height: 24px;
  flex-shrink: 0;
  padding: 0 var(--space-10);
  border-radius: var(--radius-full);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-10);
  color: var(--color-ai-button-text);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.asset-chip:hover:not(:disabled) {
  background: var(--color-brand);
  color: var(--color-text-inverse);
}

.asset-chip:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.asset-chip--brand {
  background: var(--color-brand);
  color: var(--color-text-inverse);
}

.asset-chip--brand:hover:not(:disabled) {
  background: var(--color-brand-hover);
}

.asset-hint {
  margin: 0;
  font-size: var(--font-size-11);
  color: var(--color-text-muted);
}

.asset-search {
  display: flex;
  align-items: center;
  gap: var(--space-8);
  height: 36px;
  padding: 0 var(--space-6) 0 var(--space-10);
  border: 1px solid var(--color-border-input);
  border-radius: var(--radius-10);
  background: var(--color-bg-input);
  transition: border-color 0.15s, background 0.15s;
}

.asset-search:focus-within {
  border-color: var(--color-brand);
  background: var(--color-bg-card);
}

.asset-search__icon {
  flex-shrink: 0;
  color: var(--color-text-muted);
}

.asset-search input {
  flex: 1;
  min-width: 0;
  height: 100%;
  border: 0;
  background: transparent;
  font-size: var(--font-size-12);
  color: var(--color-text-primary);
}

.asset-search input::placeholder {
  color: var(--color-text-muted);
}

.asset-search input:focus {
  outline: none;
}

.asset-search__submit {
  height: 26px;
  padding: 0 var(--space-14);
  border-radius: var(--radius-7);
  background: var(--color-ai-button-bg);
  font-size: var(--font-size-11);
  font-weight: var(--font-weight-medium);
  color: var(--color-ai-button-text);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.asset-search__submit:hover:not(:disabled) {
  background: var(--color-brand);
  color: var(--color-text-inverse);
}

.asset-search__submit:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}
</style>
