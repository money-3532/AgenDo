import { createRouter, createWebHistory } from 'vue-router'
import CalendarView from '@/views/CalendarView.vue'
import TodosView from '@/views/TodosView.vue'
import NotesView from '@/views/NotesView.vue'
import LoginView from '@/views/LoginView.vue'
import AccountSettingsView from '@/views/AccountSettingsView.vue'
import { getCurrentUser } from '@/api'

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

router.beforeEach(async (to) => {
  if (to.meta.public) return
  try {
    await getCurrentUser()
  } catch {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
})

window.addEventListener('agendo:session-expired', () => {
  const current = router.currentRoute.value
  if (current.matched.length && !current.meta.public) {
    void router.replace({ name: 'login', query: { redirect: current.fullPath } })
  }
})

export default router
