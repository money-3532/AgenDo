import { request } from './http'

const publicKey = import.meta.env.VITE_AGENDO_PUSH_PUBLIC_KEY?.trim()
const storageKey = 'agendo:push-device'
const base = import.meta.env.BASE_URL
let registrationPromise

export function canUsePush() {
  return !!(publicKey && window.isSecureContext && 'Notification' in window
    && 'serviceWorker' in navigator && 'PushManager' in window)
}
function registration() {
  registrationPromise ??= navigator.serviceWorker.register(base + 'push-worker.js', { scope: base })
    .then(() => navigator.serviceWorker.ready)
    .catch(error => { registrationPromise = null; throw error })
  return registrationPromise
}
function savedDevice() {
  try { return JSON.parse(localStorage.getItem(storageKey)) } catch { return null }
}
export async function isDeviceEnabled(account) {
  if (!canUsePush() || Notification.permission !== 'granted') return false
  const device = savedDevice()
  if (device?.account !== account) return false
  const reg = await navigator.serviceWorker.getRegistration(base)
  const subscription = await reg?.pushManager.getSubscription()
  return !!subscription && device.endpoint === subscription.endpoint
}
async function revoke(id) {
  try {
    await request('/push-subscriptions/' + encodeURIComponent(id), { method: 'DELETE' })
  } catch (error) {
    if (error.status !== 404) throw error
  }
}
function decodeKey(value) {
  return Uint8Array.from(atob(value.replace(/-/g, '+').replace(/_/g, '/')), character => character.charCodeAt(0))
}
export async function enableDevice(account, permission) {
  if (!canUsePush()) throw new Error('当前环境暂未提供设备推送')
  if (permission !== 'granted') throw new Error('浏览器未允许通知，仍可在站内查看提醒')
  const reg = await registration()
  const previous = savedDevice()
  let subscription = await reg.pushManager.getSubscription()
  const key = decodeKey(publicKey)
  const currentKey = subscription && new Uint8Array(subscription.options.applicationServerKey)
  const needsReplacement = subscription && (previous?.account !== account
    || currentKey.length !== key.length || currentKey.some((byte, i) => byte !== key[i]))
  if (previous?.account === account && (!subscription || previous.endpoint !== subscription.endpoint || needsReplacement)) {
    await revoke(previous.id)
    localStorage.removeItem(storageKey)
  }
  if (needsReplacement) {
    await subscription.unsubscribe()
    subscription = null
  }
  subscription ??= await reg.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: key })
  const { endpoint, expirationTime, keys } = subscription.toJSON()
  const result = await request('/push-subscriptions', { method: 'POST', body: { endpoint, expirationTime, keys } })
  localStorage.setItem(storageKey, JSON.stringify({ account, id: result.id, endpoint }))
}
export async function disableDevice(account) {
  const device = savedDevice()
  if (device?.account !== account) return
  await revoke(device.id)
  const reg = await navigator.serviceWorker.getRegistration(base)
  const subscription = await reg?.pushManager.getSubscription()
  if (subscription?.endpoint === device.endpoint) await subscription.unsubscribe()
  localStorage.removeItem(storageKey)
}
export async function refreshDeviceBinding(account) {
  if (!(await isDeviceEnabled(account))) return false
  const reg = await navigator.serviceWorker.getRegistration(base)
  const subscription = await reg.pushManager.getSubscription()
  if (!subscription) return false
  const { endpoint, expirationTime, keys } = subscription.toJSON()
  const result = await request('/push-subscriptions', { method: 'POST', body: { endpoint, expirationTime, keys } })
  localStorage.setItem(storageKey, JSON.stringify({ account, id: result.id, endpoint }))
  return true
}
