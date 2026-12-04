<script setup>
import { onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import AppLayout from '@/components/layout/AppLayout.vue'
import AppModal from '@/components/ui/AppModal.vue'
import { searchEntries } from '@/api'
import {
  assetContent, createAssetRelation, getAsset, getAssetReferences, getReferenceTitle,
  listLibrary, recycleAsset, removeAssetReference, saveFile, updateAsset,
} from '@/api/resources'

const route = useRoute()
const q = ref('')
const assets = ref([])
const selected = ref(null)
const references = ref([])
const targets = ref([])
const queryTarget = ref('')
const form = ref({})
const fileInput = ref(null)
const hasFile = ref(false)
const busy = ref(false)
const error = ref('')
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
function selectFile(event) {
  intent = event.target.files[0] ? { file: event.target.files[0] } : undefined
  hasFile.value = !!intent
}
function upload() {
  return run(async () => {
    const asset = await saveFile(intent, true)
    intent = undefined
    hasFile.value = false
    fileInput.value.value = ''
    await load()
    await open(asset.id)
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
  })
}
onMounted(() => run(async () => {
  await load()
  if (route.params.id) await open(route.params.id)
}))
watch(() => route.params.id, id => { if (id) void run(() => open(id)) })
</script>

<template>
  <AppLayout>
    <section class="resource-panel">
      <form class="resource-toolbar" @submit.prevent="run(load)">
        <input v-model="q" type="search" aria-label="搜索资料库" placeholder="名称、用途或关键词" maxlength="200" />
        <button class="resource-button" :disabled="busy">查找</button>
      </form>
      <div class="resource-toolbar">
        <label>上传文件 <input ref="fileInput" type="file" accept=".pdf,.docx,.png,.jpg,.jpeg" :disabled="busy" @change="selectFile" /></label>
        <button class="resource-button resource-button--primary" type="button" :disabled="!hasFile || busy" @click="upload">保存到资料库</button>
      </div>
      <p v-if="error && !selected" role="alert">{{ error }}</p>
      <p v-if="!assets.length && !busy">没有匹配的文件</p>
      <ul class="resource-list">
        <li v-for="asset in assets" :key="asset.id">
          <button type="button" :disabled="busy" @click="run(() => open(asset.id))">{{ asset.displayName }}</button>
          <a :href="assetContent(asset.id, true)">下载</a>
        </li>
      </ul>
    </section>
    <AppModal v-if="selected" title="文件详情" @close="!busy && (selected = null)">
      <form class="resource-form" @submit.prevent="saveMetadata">
        <label>文件名称 <input v-model="form.displayName" required maxlength="255" /></label>
        <label>用途 <input v-model="form.purpose" maxlength="500" /></label>
        <label>关键词 <input v-model="form.keywords" placeholder="用逗号分隔" /></label>
        <label><input v-model="form.inLibrary" type="checkbox" /> 加入资料库</label>
        <button class="resource-button resource-button--primary" :disabled="busy">保存更改</button>
      </form>
      <div class="resource-toolbar">
        <a :href="assetContent(selected.id)" target="_blank" rel="noopener">打开</a>
        <a :href="assetContent(selected.id, true)">下载</a>
        <button class="resource-button" type="button" :disabled="busy" @click="remove">移入回收箱</button>
      </div>
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-if="references.length">文件引用</p>
      <ul class="resource-list">
        <li v-for="item in references" :key="item.relationId ?? item.ref.id">
          <span>{{ item.title }}{{ item.inRecycleBin ? ' · 回收箱' : '' }}</span>
          <button class="resource-button" type="button" :disabled="busy"
            @click="run(async () => { await removeAssetReference(selected.id, item); await readReferences(selected.id) })">解除引用</button>
        </li>
      </ul>
      <form class="resource-form" @submit.prevent="run(async () => { targets = await searchEntries(queryTarget.trim()) })">
        <input v-model="queryTarget" type="search" aria-label="搜索要关联的事项" placeholder="搜索要关联的事项" maxlength="200" required />
        <button class="resource-button" :disabled="busy">搜索事项</button>
      </form>
      <ul class="resource-list">
        <li v-for="item in targets" :key="item.id">
          <span>{{ item.title }}</span>
          <button class="resource-button" type="button" :disabled="busy"
            @click="run(async () => { await createAssetRelation(selected.id, item.ref); await readReferences(selected.id); targets = [] })">关联</button>
        </li>
      </ul>
    </AppModal>
  </AppLayout>
</template>

<style src="@/styles/resource-panel.css"></style>
