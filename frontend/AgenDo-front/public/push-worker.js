self.addEventListener('push', event => {
  let notice
  try { notice = event.data?.json() } catch { notice = null }
  const id = String(notice?.notificationId ?? '')
  if (!/^[1-9][0-9]*$/.test(id)) return
  event.waitUntil(self.registration.showNotification('AgenDO 提醒', {
    body: '你有一条新提醒，打开 AgenDO 查看。',
    tag: 'agendo-' + id,
    data: { id },
  }))
})

self.addEventListener('notificationclick', event => {
  event.notification.close()
  const id = String(event.notification.data?.id || '')
  if (!/^[1-9][0-9]*$/.test(id)) return
  const target = new URL(self.registration.scope)
  target.searchParams.set('notification', id)
  event.waitUntil((async () => {
    const clients = await self.clients.matchAll({ type: 'window', includeUncontrolled: true })
    for (const client of clients) {
      if (client.url.startsWith(self.registration.scope) && client.focus) {
        await client.navigate(target.href)
        await client.focus()
        return
      }
    }
    await self.clients.openWindow(target.href)
  })())
})
