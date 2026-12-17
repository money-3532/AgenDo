// 智能任务工作台对话历史：按「会话」隔离存储，每个账号下可有多条会话
// DB v2 结构：
//   accounts          —— v1 遗留 store，仅用于迁移读取，迁移后不再写入
//   sessions          —— 会话元数据 { id, account, title, createdAt, updatedAt }，按 account 建索引
//   session_messages  —— 会话内容 { id, messages, plan, questions }，id 与会话元数据一致

const ACCOUNTS = 'accounts'
const SESSIONS = 'sessions'
const SESSION_MESSAGES = 'session_messages'

let database

function logError(stage, err) {
  // eslint-disable-next-line no-console
  console.error('[chatHistory]', stage, err)
}

function genId() {
  return 'sess_' + (typeof crypto !== 'undefined' && crypto.randomUUID
    ? crypto.randomUUID()
    : Date.now().toString(36) + Math.random().toString(36).slice(2, 8))
}

function deriveTitle(messages) {
  const first = (messages || []).find((m) => m.role === 'user')
  const text = String(first?.text || '').replace(/\s+/g, ' ').trim()
  return text ? text.slice(0, 24) : '新对话'
}

/** 写入 IndexedDB 前净化：剥离 Vue reactive 代理与不可结构化克隆的值，避免 DataCloneError 导致写入失败 */
function sanitize(value) {
  if (value == null) return value
  try {
    return JSON.parse(JSON.stringify(value))
  } catch (err) {
    // 序列化失败时记录而非静默丢弃，便于定位混入不可克隆值的来源
    logError('sanitize', err)
    return null
  }
}

function openDatabase() {
  if (database) return database
  database = new Promise((resolve, reject) => {
    let settled = false
    const opening = indexedDB.open('agendo-chat', 2)
    // 任何失败都清空单例，保证下次调用能重新打开，避免一次阻塞永久卡死
    const fail = (err) => {
      if (settled) return
      settled = true
      database = null
      logError('open', err)
      reject(err)
    }
    opening.onupgradeneeded = (event) => {
      try {
        const db = event.target.result
        if (!db.objectStoreNames.contains(ACCOUNTS)) db.createObjectStore(ACCOUNTS)
        if (!db.objectStoreNames.contains(SESSIONS)) {
          const store = db.createObjectStore(SESSIONS, { keyPath: 'id' })
          store.createIndex('byAccount', 'account', { unique: false })
        }
        if (!db.objectStoreNames.contains(SESSION_MESSAGES)) {
          db.createObjectStore(SESSION_MESSAGES, { keyPath: 'id' })
        }
        // v1 -> v2 迁移：把旧版「按账号存一条大记录」转成一条默认会话
        if (event.oldVersion < 2 && db.objectStoreNames.contains(ACCOUNTS)) {
          const tx = event.target.transaction
          const accounts = tx.objectStore(ACCOUNTS)
          const sessions = tx.objectStore(SESSIONS)
          const messages = tx.objectStore(SESSION_MESSAGES)
          accounts.openCursor().onsuccess = (e) => {
            const cursor = e.target.result
            if (!cursor) return
            const account = cursor.key
            const history = cursor.value || {}
            const msgs = Array.isArray(history.messages) ? history.messages : []
            const now = Date.now()
            const meta = {
              id: genId(),
              account,
              title: deriveTitle(msgs),
              createdAt: msgs[0]?.at || now,
              updatedAt: msgs.at(-1)?.at || now,
            }
            sessions.add(meta)
            messages.add({ id: meta.id, messages: msgs, plan: history.plan || null })
            cursor.continue()
          }
        }
      } catch (err) {
        fail(err)
      }
    }
    opening.onsuccess = () => { if (!settled) { settled = true; resolve(opening.result) } }
    opening.onerror = () => fail(opening.error)
    opening.onblocked = () => fail({ name: 'Blocked', message: 'upgrade blocked by an open connection' })
    // 兜底：8 秒未完成判定为卡死，重置单例允许重试，避免整个工作台永久不可用
    setTimeout(() => fail({ name: 'Timeout', message: 'indexedDB open timed out' }), 8000)
  })
  return database
}

/** 列出某账号下所有会话元数据，按更新时间倒序 */
export async function listSessions(account) {
  const db = await openDatabase()
  return new Promise((resolve, reject) => {
    const req = db.transaction(SESSIONS).objectStore(SESSIONS).index('byAccount').getAll(account)
    req.onsuccess = () => resolve((req.result || []).sort((a, b) => b.updatedAt - a.updatedAt))
    req.onerror = () => { logError('listSessions', req.error); reject(req.error) }
  })
}

/** 读取单个会话的消息与计划快照 */
export async function readSession(id) {
  const db = await openDatabase()
  return new Promise((resolve, reject) => {
    const req = db.transaction(SESSION_MESSAGES).objectStore(SESSION_MESSAGES).get(id)
    req.onsuccess = () => resolve(req.result || null)
    req.onerror = () => { logError('readSession', req.error); reject(req.error) }
  })
}

/** 写入（新增或覆盖）一条会话的元数据与内容，返回最新元数据 */
export async function writeSession(account, session) {
  const db = await openDatabase()
  return new Promise((resolve, reject) => {
    let transaction
    try {
      transaction = db.transaction([SESSIONS, SESSION_MESSAGES], 'readwrite')
    } catch (err) {
      logError('writeSession:tx-create', err)
      reject(err)
      return
    }
    const now = Date.now()
    const meta = {
      id: session.id,
      account,
      title: session.title ?? '新对话',
      createdAt: session.createdAt ?? now,
      updatedAt: session.updatedAt ?? now,
    }
    transaction.objectStore(SESSIONS).put(meta)
    transaction.objectStore(SESSION_MESSAGES).put({
      id: session.id,
      messages: sanitize(session.messages) || [],
      plan: sanitize(session.plan) ?? null,
      questions: sanitize(session.questions) ?? null,
    })
    transaction.oncomplete = () => resolve(meta)
    transaction.onabort = () => { logError('writeSession:abort', transaction.error); reject(transaction.error) }
  })
}

/** 局部更新会话元数据（标题/时间），不触碰消息体 */
export async function updateSessionMeta(id, patch) {
  const db = await openDatabase()
  return new Promise((resolve, reject) => {
    const transaction = db.transaction(SESSIONS, 'readwrite')
    const store = transaction.objectStore(SESSIONS)
    const getReq = store.get(id)
    getReq.onsuccess = () => {
      const meta = getReq.result
      if (!meta) return
      store.put({ ...meta, ...patch })
    }
    transaction.oncomplete = () => resolve()
    transaction.onabort = () => reject(transaction.error)
  })
}

/** 删除一条会话（元数据与消息一并清除） */
export async function deleteSessionRecord(id) {
  const db = await openDatabase()
  return new Promise((resolve, reject) => {
    const transaction = db.transaction([SESSIONS, SESSION_MESSAGES], 'readwrite')
    transaction.objectStore(SESSIONS).delete(id)
    transaction.objectStore(SESSION_MESSAGES).delete(id)
    transaction.oncomplete = () => resolve()
    transaction.onabort = () => reject(transaction.error)
  })
}
