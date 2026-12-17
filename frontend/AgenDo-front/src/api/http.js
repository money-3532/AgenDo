import { mockRequest } from './mock/server'

// mock 模式在请求层拦截：上层 entries/notes/index 等函数无需区分数据来源
const USE_MOCK = import.meta.env.VITE_API_MODE === 'mock'

let csrfToken
let sessionRequest

// 写请求失败统一广播，由 main.js 转成 toast；401 走 session-expired 流程，不重复提示
// 读请求只有断网或服务端异常才提示，404 等业务结果由调用方自行处理
function notifyError(error, method) {
  if (error.status === 401) return
  if (method === 'GET' && error.status && error.status < 500) return
  window.dispatchEvent(new CustomEvent('agendo:api-error', { detail: { message: error.message } }))
}

export class ApiError extends Error {
  constructor(message, status, code) {
    super(message)
    this.status = status
    this.code = code
  }
}

const errorMessages = {
  AUTH_REQUIRED: '登录已过期，请重新登录',
  ORIGIN_INVALID: '登录地址与后端允许的地址不一致',
  ORIGIN_FORBIDDEN: '登录地址与后端允许的地址不一致',
  FORBIDDEN: '请从配置的 AgenDo 地址访问',
  INVALID_CREDENTIALS: '账号或密码不正确',
  USERNAME_TAKEN: '该用户名已被使用',
  CONTACT_TAKEN: '该联系方式已绑定其他账号',
  CONTACT_ALREADY_BOUND: '本账号已绑定此类联系方式',
  REGISTRATION_DISABLED: '暂未开放注册',
  VERIFICATION_RATE_LIMIT: '请求过于频繁，请稍后重试',
  VERIFICATION_INVALID: '验证码错误、已过期或已使用',
  CSRF_INVALID: '会话已更新，请刷新页面后重试',
  REVISION_CONFLICT: '内容已被更新，请重新打开后再编辑',
  VALIDATION_FAILED: '请检查填写的内容',
  DEPENDENCY_UNAVAILABLE: '服务暂不可用，请稍后重试',
}

export async function request(path, { method = 'GET', body, query, headers, login = false, keepalive = false } = {}) {
  if (USE_MOCK) return mockRequest(path, { method, body, query, login })
  const params = new URLSearchParams()
  for (const [key, value] of Object.entries(query ?? {})) {
    if (value != null) params.set(key, value)
  }
  const requestHeaders = new Headers(headers)
  if (method !== 'GET' && !login) {
    if (!csrfToken) await readSession()
    requestHeaders.set('X-CSRF-Token', csrfToken)
  }
  const multipart = body instanceof FormData
  if (body !== undefined && !multipart) requestHeaders.set('Content-Type', 'application/json')
  let response
  try {
    response = await fetch('/api/v1' + path + (params.size ? '?' + params : ''), {
      credentials: 'same-origin',
      method,
      headers: requestHeaders,
      // 页面卸载前的保存使用 keepalive，避免请求被浏览器中断
      keepalive,
      ...(method !== 'GET' && body !== undefined ? { body: multipart ? body : JSON.stringify(body) } : {}),
    })
  } catch {
    const error = new ApiError('无法连接后端，请稍后重试')
    notifyError(error, method)
    throw error
  }
  if (response.status === 204) return
  const data = await response.json().catch(() => null)
  if (!response.ok) {
    if (response.status === 401 && !login) {
      csrfToken = undefined
      window.dispatchEvent(new Event('agendo:session-expired'))
    }
    const error = new ApiError(data?.fieldErrors?.[0]?.message ?? errorMessages[data?.code] ?? (
      data?.code === 'AUTH_INVALID' ? (login ? '账号或密码不正确' : '当前密码不正确') :
      response.status === 401 && login ? '账号或密码不正确' : '操作失败，请稍后重试'
    ), response.status, data?.code)
    notifyError(error, method)
    throw error
  }
  if (!data) throw new ApiError('后端返回格式无效，请检查接口部署', response.status)
  return data
}

function rememberSession(session) {
  csrfToken = session.csrfToken
  return session
}

export function readSession() {
  sessionRequest ??= request('/session').then(rememberSession).finally(() => { sessionRequest = undefined })
  return sessionRequest
}

export async function signIn(credentials) {
  return rememberSession(await request('/session', { method: 'POST', body: credentials, login: true }))
}

export async function logout() {
  await request('/session', { method: 'DELETE' })
  csrfToken = undefined
}

export async function readPages(path, query) {
  const items = []
  let cursor
  do {
    const page = await request(path, { query: { ...query, cursor } })
    items.push(...page.items)
    cursor = page.nextCursor
  } while (cursor)
  return items
}
