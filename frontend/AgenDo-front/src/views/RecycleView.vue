<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import AppLayout from '@/components/layout/AppLayout.vue'
import AppModal from '@/components/ui/AppModal.vue'
import { changeRecycle, getRelations, listRecycle, resourceTypes } from '@/api/resources'
import { refKey } from '@/api'
import { readEntry } from '@/api/entries'
import { useWorkspaceStore } from '@/stores/workspace'
import { useCalendarStore } from '@/stores/calendar'

const router = useRouter()
const ws = useWorkspaceStore()
const calendar = useCalendarStore()
const type = ref('TODO')
const list = ref([])
const busy = ref(false)
const error = ref('')
const pendingPurge = ref(null)

async function load() {
  list.value = await listRecycle(type.value)
}
async function run(action) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await action() } catch (failure) { error.value = failure.message } finally { busy.value = false }
}
function restore(item) {
  return run(async () => {
    const result = await changeRecycle(item, 'restore')
    await load()
    const relations = await getRelations(result.target)
    if (result.unavailableReferences?.length || relations.some(entry => entry.unavailable || entry.otherEndpointState === 'IN_RECYCLE_BIN')) {
      ws.showToast('已恢复，部分关联条目或附件暂时不可用')
    } else ws.showToast('已恢复')
    if (result.target.type === 'ASSET') return router.push({ name: 'library-file', params: { id: result.target.id } })
    const id = refKey(result.target, item.occurrenceNo)
    if (id?.startsWith('note:')) {
      await ws.loadNotes()
      return router.push({ name: 'note-detail', params: { id } })
    }
    if (id?.startsWith('series:')) {
      try { await readEntry(id) } catch (failure) {
        if (failure.status !== 404) throw failure
        ws.showToast('已恢复所选范围，该实例暂时不可打开')
        return router.push({ name: 'calendar' })
      }
    }
    await router.push({ name: result.target.type === 'TODO' ? 'todos' : 'calendar' })
    if (id) await calendar.openEntry(id)
  })
}
function purge() {
  return run(async () => {
    const result = await changeRecycle(pendingPurge.value, 'purge')
    pendingPurge.value = null
    ws.showToast(result?.status === 'DELETING' ? '已受理文件清理' : '已永久删除')
    await load()
  })
}
onMounted(() => run(load))
</script>

<template>
  <AppLayout>
    <section class="resource-panel">
      <div class="resource-toolbar">
        <label>条目类型
          <select v-model="type" :disabled="busy" @change="run(load)">
            <option v-for="[value, label] in resourceTypes" :key="value" :value="value">{{ label }}</option>
          </select>
        </label>
        <button class="resource-button" type="button" :disabled="busy" @click="run(load)">重新读取</button>
      </div>
      <p v-if="error && !pendingPurge" role="alert">{{ error }}</p>
      <p v-if="!list.length && !busy">此类型暂无回收项</p>
      <ul class="resource-list">
        <li v-for="item in list" :key="item.id">
          <span>{{ item.title }} · {{ new Date(item.deletedAt).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai' }) }}
            {{ { THIS: '仅本次', THIS_AND_FOLLOWING: '本次及以后', ENTIRE_SERIES: '整个系列' }[item.scope] }}</span>
          <button class="resource-button" type="button" :disabled="busy" @click="restore(item)">恢复</button>
          <button class="resource-button" type="button" :disabled="busy" @click="pendingPurge = item">永久删除</button>
        </li>
      </ul>
    </section>
    <AppModal v-if="pendingPurge" title="确认永久删除" @close="!busy && (pendingPurge = null)">
      <p>永久删除「{{ pendingPurge.title }}」后将无法恢复。</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <template #footer>
        <button class="resource-button" type="button" :disabled="busy" @click="pendingPurge = null">取消</button>
        <button class="resource-button resource-button--primary" type="button" :disabled="busy" @click="purge">确认永久删除</button>
      </template>
    </AppModal>
  </AppLayout>
</template>

<style src="@/styles/resource-panel.css"></style>
