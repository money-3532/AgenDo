import { createApp } from 'vue'
import { createPinia } from 'pinia'

import App from './App.vue'
import router from './router'
import { useWorkspaceStore } from './stores/workspace'
import { onUnauthorized } from './api/http'
import { initTheme } from './utils/theme'
import './styles/base.css'

initTheme()

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)
app.use(router)

const ws = useWorkspaceStore(pinia)

// 任意接口返回 401：清空本地会话并回到登录页（登录页自身不跳转，避免循环）
onUnauthorized(() => {
  ws.clearSession()
  const current = router.currentRoute.value
  if (current.name !== 'login') {
    router.push({ name: 'login', query: { redirect: current.fullPath } })
  }
})

// 先向后端确认会话（Cookie），再挂载应用，避免刷新时被路由守卫误判为未登录
const start = async () => {
  await ws.restoreSession()
  app.mount('#app')
}

start()
