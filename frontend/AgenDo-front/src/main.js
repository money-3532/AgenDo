import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import router from './router'
import { useWorkspaceStore } from './stores/workspace'
import { initTheme } from './utils/theme'
import './styles/base.css'

initTheme()

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)

const ws = useWorkspaceStore(pinia)

// 写请求失败统一提示；401 由会话过期事件单独处理
app.config.errorHandler = (error) => {
  if (error?.status !== 401) ws.showToast(error?.message || '操作失败，请稍后重试')
}
window.addEventListener('agendo:api-error', (event) => {
  ws.showToast(event.detail?.message || '操作失败，请稍后重试')
})

// 先向后端确认 Cookie 会话，再安装路由，避免刷新时被守卫误判为未登录
const start = async () => {
  await ws.restoreSession()
  app.use(router)

  window.addEventListener('agendo:session-expired', () => {
    ws.clearSession()
    const current = router.currentRoute.value
    if (current.name !== 'login' && !current.meta.public) {
      void router.push({ name: 'login', query: { redirect: current.fullPath } })
    }
  })

  await router.isReady()
  app.mount('#app')
}

start()
