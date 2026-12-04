/**
 * 取数层基础设施：HTTP 请求、CSRF、401、错误映射、分页解包。
 *
 * 默认 mock 模式：页面依旧走 src/api/index.js 的本地 mock，不发真实请求。
 * 接入真实后端时，把环境变量 VITE_API_MODE 设为 http，再把取数层逐项切到 request()。
 *
 * 契约依据：docs/api/Agendo_Backend_API.md（v1）
 * - 同源 + JSESSIONID Cookie 会话，写请求必须带 X-CSRF-Token
 * - 新建类写请求用 Idempotency-Key 幂等键
 * - 列表统一返回 Page<{ items, nextCursor }>
 * - 错误体统一为 { code, message, requestId, fieldErrors?, revision? }
 */

/**
 * API 基址。
 * - 同域反代（Cloudflare Worker）：保持默认的 '/api/v1'，请求由 Worker 转发到后端
 * - 直连其它域名：构建时注入 VITE_API_BASE_URL=https://api.example.com/api/v1
 */
const BASE_URL = (import.meta.env.VITE_API_BASE_URL || '/api/v1').replace(/\/+$/, '')

export const apiMode = import.meta.env?.VITE_API_MODE === 'http' ? 'http' : 'mock'

/** 业务错误码 → 面向用户的中文提示（对齐接口文档第 2 节） */
const ERROR_MESSAGES = {
  INVALID_REQUEST: '请求参数不合法，请检查后重试',
  AUTH_INVALID: '账号或密码错误',
  AUTH_REQUIRED: '登录已过期，请重新登录',
  CSRF_INVALID: '登录凭证已失效，请重新登录',
  FORBIDDEN: '没有权限执行该操作',
  RESOURCE_NOT_FOUND: '目标不存在或已被删除',
  REVISION_CONFLICT: '内容已被修改，请刷新后重试',
  STATE_CONFLICT: '当前状态不允许该操作',
  ASSET_IN_USE: '文件仍被引用，请先解除引用',
  UPLOAD_EXPIRED: '上传已过期，请重新上传',
  IDEMPOTENCY_CONFLICT: '同一请求参数不一致，请重新发起',
  PLAN_CHANGED: '计划已变化，请重新预览后确认',
  RESULT_PENDING: '操作仍在处理中，请稍后核对结果',
  UNDO_CONFLICT: '撤销条件已变化，请重新预览',
  INPUT_TOO_LARGE: '内容超过大小上限',
  UNSUPPORTED_MEDIA_TYPE: '请求格式不受支持',
  UNSUPPORTED_FILE_TYPE: '文件格式不受支持',
  VALIDATION_FAILED: '填写内容不符合要求',
  PARSE_FAILED: '文件无法解析',
  INVALID_TRANSITION: '状态流转不合法',
  DEPENDENCY_UNAVAILABLE: '服务暂时不可用，请稍后重试',
  NETWORK_ERROR: '网络连接失败，请检查网络后重试',
}

export class ApiError extends Error {
  constructor({ status = 0, code = 'UNKNOWN', message, fieldErrors = [], revision = null, requestId = null } = {}) {
    super(message || ERROR_MESSAGES[code] || '请求失败，请稍后重试')
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.fieldErrors = Array.isArray(fieldErrors) ? fieldErrors : []
    this.revision = revision
    this.requestId = requestId
  }

  /** 会话失效（需跳登录） */
  get isAuthExpired() {
    return this.status === 401
  }

  /** 修订过时（需重读资源后重新提交） */
  get isRevisionConflict() {
    return this.code === 'REVISION_CONFLICT'
  }

  /** 首个字段级错误，供表单展示 */
  get fieldMessage() {
    return this.fieldErrors[0]?.message || ''
  }
}

let csrfToken = null
let csrfPending = null
let unauthorizedHandler = null
let errorHandler = null

export const getCsrfToken = () => csrfToken

export const setCsrfToken = (token) => {
  csrfToken = token || null
}

/** 注册会话失效回调（路由层接入后跳转登录） */
export const onUnauthorized = (handler) => {
  unauthorizedHandler = handler || null
}

/** 注册统一错误回调：写请求失败（409 / 422 / 网络）时给用户提示 */
export const onApiError = (handler) => {
  errorHandler = handler || null
}

/** UUID v4：优先原生实现，非安全上下文降级 */
const createIdempotencyKey = () => {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID()
  return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, (char) => {
    const random = (Math.random() * 16) | 0
    const value = char === 'x' ? random : (random & 0x3) | 0x8
    return value.toString(16)
  })
}

/** 查询串：跳过 null / undefined / 空串，布尔转 true|false */
const toQuery = (query = {}) => {
  const pairs = Object.entries(query).filter(
    ([, value]) => value !== null && value !== undefined && value !== '',
  )
  if (!pairs.length) return ''
  const search = new URLSearchParams()
  for (const [key, value] of pairs) search.append(key, String(value))
  return `?${search.toString()}`
}

const readBody = async (response) => {
  if (response.status === 204) return null
  const text = await response.text()
  if (!text) return null
  try {
    return JSON.parse(text)
  } catch {
    return null
  }
}

const toApiError = (status, payload) =>
  new ApiError({
    status,
    code: payload?.code || `HTTP_${status}`,
    message: payload?.message,
    fieldErrors: payload?.fieldErrors,
    revision: payload?.revision,
    requestId: payload?.requestId,
  })

/** 获取会话里签发的 CSRF 令牌（写请求前调用，失败时不阻塞只读流程） */
export const fetchCsrfToken = async () => {
  if (csrfToken) return csrfToken
  if (!csrfPending) {
    csrfPending = request('GET', '/session')
      .then((session) => {
        csrfToken = session?.csrfToken || null
        return csrfToken
      })
      .catch(() => null)
      .finally(() => {
        csrfPending = null
      })
  }
  return csrfPending
}

/**
 * 统一请求入口。
 * @param {'GET'|'POST'|'PUT'|'PATCH'|'DELETE'} method
 * @param {string} path 以 / 开头的资源路径，如 '/todos'
 * @param {{query?: object, body?: object, headers?: object, idempotent?: boolean, retryOnCsrf?: boolean}} options
 */
export const request = async (method, path, options = {}) => {
  const { query, body, headers = {}, idempotent = false, retryOnCsrf = true } = options
  const upper = method.toUpperCase()
  const isWrite = upper !== 'GET' && upper !== 'HEAD'
  const url = `${BASE_URL}${path}${toQuery(query)}`
  const finalHeaders = { Accept: 'application/json', ...headers }

  if (body !== undefined) finalHeaders['Content-Type'] = 'application/json'
  if (isWrite) {
    const token = await fetchCsrfToken()
    if (token) finalHeaders['X-CSRF-Token'] = token
    if (idempotent) finalHeaders['Idempotency-Key'] = createIdempotencyKey()
  }

  let response
  try {
    response = await fetch(url, {
      method: upper,
      credentials: 'include',
      headers: finalHeaders,
      body: body === undefined ? undefined : JSON.stringify(body),
    })
  } catch {
    const error = new ApiError({ code: 'NETWORK_ERROR' })
    errorHandler?.(error)
    throw error
  }

  const payload = await readBody(response)

  if (response.status === 401) {
    csrfToken = null
    unauthorizedHandler?.()
    throw toApiError(401, payload)
  }

  // CSRF 失效：重新读取会话令牌后重试一次
  if (response.status === 403 && payload?.code === 'CSRF_INVALID' && retryOnCsrf) {
    csrfToken = null
    await fetchCsrfToken()
    return request(method, path, { ...options, retryOnCsrf: false })
  }

  if (!response.ok) {
    const error = toApiError(response.status, payload)
    errorHandler?.(error)
    throw error
  }
  return payload
}

/** 分页解包：Page<{ items, nextCursor }> → { items, nextCursor } */
export const unwrapPage = (page) => ({
  items: Array.isArray(page?.items) ? page.items : [],
  nextCursor: page?.nextCursor ?? null,
})

/**
 * 按游标拉全量分页数据。
 * 游标必须用于签发时的原查询，因此复用同一份 query。
 */
export const fetchAllPages = async (path, { query = {}, limit = 100, maxPages = 20, ...rest } = {}) => {
  const items = []
  let cursor = null
  for (let pageIndex = 0; pageIndex < maxPages; pageIndex += 1) {
    const page = unwrapPage(
      await request('GET', path, {
        ...rest,
        query: { ...query, limit, ...(cursor ? { cursor } : {}) },
      }),
    )
    items.push(...page.items)
    if (!page.nextCursor) break
    cursor = page.nextCursor
  }
  return items
}

/** 会话相关：登录 / 查询 / 登出（Origin 由浏览器自动携带，不可手动设置） */
export const login = (username, password) =>
  request('POST', '/session', { body: { username, password } }).then((session) => {
    csrfToken = session?.csrfToken || null
    return session
  })

export const fetchSession = async () => {
  const session = await request('GET', '/session')
  csrfToken = session?.csrfToken || null
  return session
}

export const logout = async () => {
  await request('DELETE', '/session')
  csrfToken = null
}
