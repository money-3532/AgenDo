import { createRouter, createWebHistory } from 'vue-router'
import CalendarView from '@/views/CalendarView.vue'
import TodosView from '@/views/TodosView.vue'
import NotesView from '@/views/NotesView.vue'
import LoginView from '@/views/LoginView.vue'
import AccountSettingsView from '@/views/AccountSettingsView.vue'
import { useWorkspaceStore } from '@/stores/workspace'
import { useCalendarStore } from '@/stores/calendar'
import { useAiStore } from '@/stores/ai'

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes: [
    { path: '/', name: 'calendar', component: CalendarView },
    { path: '/todos', name: 'todos', component: TodosView },
    { path: '/notes', name: 'notes', component: NotesView },
    { path: '/notes/:id', name: 'note-detail', component: NotesView },
    { path: '/library', name: 'library', component: () => import('@/views/LibraryView.vue') },
    { path: '/library/:id', name: 'library-file', component: () => import('@/views/LibraryView.vue') },
    { path: '/recycle-bin', name: 'recycle', component: () => import('@/views/RecycleView.vue') },
    { path: '/login', name: 'login', component: LoginView, meta: { public: true } },
    { path: '/register', name: 'register', component: LoginView, meta: { public: true } },
    { path: '/reset-password', name: 'reset-password', component: LoginView, meta: { public: true } },
    { path: '/account', name: 'account-settings', component: AccountSettingsView },
    { path: '/:pathMatch(.*)*', redirect: '/' },
  ],
})

router.beforeEach((to) => {
  const ws = useWorkspaceStore()
  if (!to.meta.public && !ws.isAuthenticated) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  if (to.name === 'login' && ws.isAuthenticated) return { name: 'calendar' }
  return true
})

// 回到登录页意味着当前账号上下文已结束，避免下一账号看到旧缓存
router.afterEach((to) => {
  if (to.name !== 'login') return
  useWorkspaceStore().$reset()
  useCalendarStore().$reset()
  useAiStore().$reset()
})

export default router
