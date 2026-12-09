<script setup>
import { computed, onMounted, ref } from 'vue'
import AppModal from '@/components/ui/AppModal.vue'
import { listAssets, saveFile } from '@/api/resources'

defineEmits(['close', 'select'])
const assets = ref([])
const q = ref('')
const busy = ref(false)
const error = ref('')
let intent
const results = computed(() => assets.value.filter(asset => {
  const term = q.value.trim().toLocaleLowerCase()
  return [asset.displayName, asset.purpose, ...(asset.keywords || [])].some(value => value?.toLocaleLowerCase().includes(term))
}))
async function run(action) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await action() } catch (failure) { error.value = failure.message } finally { busy.value = false }
}
function upload(event) {
  const file = event.target.files[0]
  intent = file ? { file } : undefined
  hasFile.value = !!intent
}
const hasFile = ref(false)
onMounted(() => run(async () => { assets.value = await listAssets() }))
</script>

<template>
  <AppModal title="添加附件" @close="!busy && $emit('close')">
    <div class="resource-form">
      <label>查找已保存文件 <input v-model="q" type="search" /></label>
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-if="busy" role="status">正在处理…</p>
      <ul class="resource-list">
        <li v-for="asset in results" :key="asset.id">
          <button type="button" :disabled="busy" @click="$emit('select', asset)">{{ asset.displayName }}</button>
        </li>
      </ul>
      <label>上传文件 <input type="file" accept=".pdf,.docx,.png,.jpg,.jpeg" :disabled="busy" @change="upload" /></label>
      <button class="resource-button resource-button--primary" type="button" :disabled="!hasFile || busy" @click="run(async () => $emit('select', await saveFile(intent, false)))">保存并添加</button>
    </div>
  </AppModal>
</template>

<style src="@/styles/resource-panel.css"></style>
