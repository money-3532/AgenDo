<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import AppLayout from '@/components/layout/AppLayout.vue'
import AppIcon from '@/components/ui/AppIcon.vue'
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
const busy = ref(false)
const error = ref('') // 恢复/永久删除等操作错误；列表读取错误见 listError
const pendingPurge = ref(null)
/** 各分类缓存：{ [type]: { items, error, latest } }，切换分类不再重复请求 */
const cache = ref({})
const counts = computed(() => {
  const result = {}
  for (const [value] of resourceTypes) result[value] = cache.value[value]?.items.length || 0
  return result
})
const list = computed(() => cache.value[type.value]?.items || [])
const listError = computed(() => cache.value[type.value]?.error || '')

/** 读取缺失（或强制刷新）的分类；单分类失败只记入缓存，不影响其他分类展示 */
async function loadAll({ pick = false, force = false } = {}) {
  const types = resourceTypes.map(([value]) => value)
  const missing = force ? types : types.filter((value) => !cache.value[value])
  if (missing.length) {
    const settled = await Promise.allSettled(missing.map((value) => listRecycle(value)))
    missing.forEach((value, index) => {
      const result = settled[index]
      if (result.status === 'fulfilled') {
        const items = result.value
        const latest = items.reduce((newest, item) => (item.deletedAt > newest ? item.deletedAt : newest), '')
        cache.value[value] = { items, error: '', latest }
      } else {
        cache.value[value] = { items: [], error: result.reason?.message || '读取失败', latest: '' }
      }
    })
  }
  // 默认停在最近有移入动作的分类：刚移走文件就打开回收箱时能直接看到它
  if (pick) {
    const newest = types.reduce((best, value) => {
      const current = cache.value[value]?.latest || ''
      const bestLatest = best ? (cache.value[best]?.latest || '') : ''
      return !best || current > bestLatest ? value : best
    }, null)
    if (newest) type.value = newest
  }
}

function invalidate(value) {
  delete cache.value[value]
}
async function run(action) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await action() } catch (failure) { error.value = failure.message } finally { busy.value = false }
}
function switchType(value) {
  if (type.value === value || busy.value) return
  type.value = value
  if (cache.value[value]) return // 命中缓存，直接展示
  run(() => loadAll())
}
function restore(item) {
  return run(async () => {
    const result = await changeRecycle(item, 'restore')
    invalidate(type.value)
    await loadAll()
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
    invalidate(type.value)
    await loadAll()
  })
}
onMounted(() => run(() => loadAll({ pick: true })))
</script>

<template>
  <AppLayout>
    <section class="resource-panel">
      <div class="recycle-head">
        <div class="recycle-types" role="group" aria-label="条目类型">
          <button
            v-for="[value, label] in resourceTypes"
            :key="value"
            class="recycle-types__chip"
            :class="{ 'recycle-types__chip--active': type === value }"
            type="button"
            :aria-pressed="type === value"
            :disabled="busy"
            @click="switchType(value)"
          >
            {{ label }}<span v-if="counts[value]" class="recycle-types__count">{{ counts[value] }}</span>
          </button>
        </div>
        <button class="recycle-refresh" type="button" :disabled="busy" @click="run(() => loadAll({ force: true }))">
          <AppIcon name="refresh-cw" :size="13" />
          <span>重新读取</span>
        </button>
      </div>
      <p v-if="(listError || error) && !pendingPurge" role="alert">{{ listError || error }}</p>
      <div v-if="!list.length && !busy && !listError && !error" class="recycle-empty">
        <span class="recycle-empty__icon"><AppIcon name="trash" :size="16" /></span>
        <span>此类型暂无回收项</span>
      </div>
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

<style scoped>
.recycle-head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: var(--space-10);
  padding-bottom: var(--space-16);
  margin-bottom: var(--space-8);
  border-bottom: 1px solid var(--color-border);
}

.recycle-types {
  display: inline-flex;
  flex-wrap: wrap;
  gap: var(--space-2);
  padding: var(--space-3);
  border-radius: var(--radius-10);
  background: var(--color-view-switch-bg);
}

.recycle-types__chip {
  height: 26px;
  padding: 0 var(--space-12);
  border-radius: var(--radius-7);
  font-size: var(--font-size-11);
  color: var(--color-text-secondary);
  cursor: pointer;
  transition: background 0.15s, color 0.15s;
}

.recycle-types__chip:hover:not(:disabled):not(.recycle-types__chip--active) {
  background: var(--color-bg-card);
  color: var(--color-text-primary);
}

.recycle-types__chip--active {
  background: var(--color-bg-card);
  box-shadow: inset 0 0 0 1px var(--color-border);
  font-weight: var(--font-weight-medium);
  color: var(--color-text-strong);
}

.recycle-types__chip:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}

.recycle-types__count {
  margin-left: var(--space-4);
  font-size: var(--font-size-9);
  opacity: 0.7;
}

.recycle-refresh {
  display: inline-flex;
  align-items: center;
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

.recycle-refresh:hover:not(:disabled) {
  border-color: var(--color-brand);
  background: var(--color-bg-input);
  color: var(--color-brand);
}

.recycle-refresh:disabled {
  cursor: not-allowed;
  opacity: 0.5;
}

.recycle-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: var(--space-10);
  padding: var(--space-48) 0;
  font-size: var(--font-size-12);
  color: var(--color-text-muted);
}

.recycle-empty__icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  border-radius: var(--radius-full);
  background: var(--color-chip-neutral-bg);
  color: var(--color-text-muted);
}
</style>
