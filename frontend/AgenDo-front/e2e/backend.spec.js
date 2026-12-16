import process from 'node:process'
import { randomUUID } from 'node:crypto'
import { expect, test } from '@playwright/test'

const password = process.env.AGENDO_E2E_PASSWORD
// eslint-disable-next-line playwright/no-skipped-test -- These tests only write to an explicitly configured test account.
test.skip(!password, '需要独立联调运行包和合成账号')
test.describe.configure({ timeout: 60000 })

async function login(page, username = 'phase01_a') {
  await page.goto('./login')
  await page.getByLabel('用户名', { exact: true }).fill(username)
  await page.locator('input[autocomplete="current-password"]').fill(password)
  const [session] = await Promise.all([
    page.waitForResponse((response) => response.url().endsWith('/api/v1/session') && response.request().method() === 'POST'),
    page.getByRole('button', { name: '登录', exact: true }).click(),
  ])
  expect(session.status()).toBe(200)
  await expect(page.locator('.account__name')).toHaveText(username, { timeout: 15000 })
}

async function createFromDrawer(page, name, title, endpoint) {
  await page.getByRole('button', { name }).first().click()
  const drawer = page.getByRole('dialog', { name: '编辑条目' })
  await drawer.getByLabel('标题').fill(title)
  const [response] = await Promise.all([
    page.waitForResponse((item) => item.url().endsWith(endpoint) && item.request().method() === 'POST'),
    drawer.getByRole('button', { name: '保存更改' }).click(),
  ])
  expect(response.status()).toBe(201)
  await expect(drawer).toBeHidden()
  return response.json()
}

test('真实会话、账号隔离、失效和退出', async ({ page, browser, baseURL }) => {
  await login(page)
  const session = await page.request.get('/api/v1/session')
  expect(session.status()).toBe(200)
  const csrfToken = (await session.json()).csrfToken
  const rejected = await page.request.post('/api/v1/todos', { data: { title: '无会话令牌' } })
  expect(rejected.status()).toBe(403)
  const created = await page.request.post('/api/v1/todos', {
    headers: { 'X-CSRF-Token': csrfToken }, data: { title: '仅账号 A 可读取 ' + randomUUID() },
  })
  expect(created.status()).toBe(201)
  const { id } = await created.json()
  const stale = await page.request.patch('/api/v1/todos/' + id, {
    headers: { 'X-CSRF-Token': csrfToken }, data: { title: '过时的修改', revision: '999' },
  })
  expect(stale.status()).toBe(409)
  expect((await stale.json()).code).toBe('REVISION_CONFLICT')
  const other = await browser.newContext({ baseURL })
  try {
    const otherPage = await other.newPage()
    await login(otherPage, 'phase01_b')
    expect((await otherPage.request.get('/api/v1/todos/' + id)).status()).toBe(404)
  } finally {
    await other.close()
  }
  await page.locator('.account').click()
  await page.getByRole('button', { name: '退出登录' }).click()
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible()
  expect((await page.request.get('/api/v1/session')).status()).toBe(401)
  await login(page)
  await page.context().clearCookies()
  await page.reload()
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible()
})

test('助手须经明确确认才执行真实计划', async ({ page }) => {
  await login(page)
  const title = '需要确认的待办 ' + randomUUID().slice(0, 8)
  await page.route('**/api/v1/agent/analyze', (route) => route.fulfill({
    json: { kind: 'CANDIDATES', candidates: [{ clientId: 'c1', action: 'TODO_CREATE', draft: { title } }], questions: [] },
  }))
  await page.getByRole('button', { name: '智能任务工作台' }).click()
  const drawer = page.getByRole('dialog', { name: '智能任务工作台' })
  await drawer.getByRole('textbox').fill('请创建一个需要确认的待办')
  await drawer.getByRole('button', { name: '发送' }).click()
  await drawer.getByRole('button', { name: '预览选中的操作' }).click()
  await expect(drawer.getByText(title, { exact: false })).toBeVisible()
  const list = () => page.request.get('/api/v1/todos?q=' + encodeURIComponent(title)).then((response) => response.json())
  expect((await list()).items).toHaveLength(0)
  await drawer.getByRole('button', { name: '确认执行 1 个步骤' }).click()
  await expect(drawer.getByText('已结束')).toBeVisible()
  expect((await list()).items).toEqual([expect.objectContaining({ title })])
  await page.reload()
  await page.getByRole('button', { name: '智能任务工作台' }).click()
  await drawer.getByRole('button', { name: '历史对话' }).click()
  await expect(drawer.getByText('请创建一个需要确认的待办', { exact: true })).toBeVisible()
})

test('从现有页面写入待办、日程和备忘，刷新后重新读取', async ({ page }) => {
  await login(page)
  const suffix = randomUUID().slice(0, 8)
  const eventTitle = '浏览器日程 ' + suffix
  const todoTitle = '浏览器待办 ' + suffix
  const noteTitle = '浏览器备忘 ' + suffix
  await createFromDrawer(page, /新建条目|新建日程/, eventTitle, '/api/v1/calendar/events')
  await page.reload()
  await expect(page.getByText(eventTitle, { exact: true }).first()).toBeVisible()

  await page.goto('./todos')
  const todo = await createFromDrawer(page, /新建待办/, todoTitle, '/api/v1/todos')
  await page.reload()
  const row = page.locator('.todo-row').filter({ hasText: todoTitle })
  const [completed] = await Promise.all([
    page.waitForResponse((item) => item.url().endsWith('/api/v1/todos/' + todo.id + '/state')),
    row.getByRole('button', { name: '标记为已完成' }).click(),
  ])
  expect((await completed.json()).status).toBe('COMPLETED')
  await page.reload()
  const saved = await page.request.get('/api/v1/todos/' + todo.id)
  expect(await saved.json()).toMatchObject({ status: 'COMPLETED' })

  await page.goto('./notes')
  const [noteResponse] = await Promise.all([
    page.waitForResponse((item) => item.url().endsWith('/api/v1/notes') && item.request().method() === 'POST'),
    page.getByRole('button', { name: /新建备忘|新建笔记/ }).first().click(),
  ])
  const note = await noteResponse.json()
  await expect(page).toHaveURL(new RegExp('/notes/note:' + note.id + '$'))
  const title = page.getByLabel('笔记标题')
  await title.fill(noteTitle)
  await title.press('Tab')
  await expect(page.locator('.sidebar').getByText(noteTitle, { exact: true })).toBeVisible()
  await page.reload()
  await expect(title).toHaveValue(noteTitle)
  await page.getByRole('button', { name: '添加块' }).click()
  await page.getByRole('button', { name: '文本', exact: true }).click()
  const content = '正文保存 ' + suffix
  await page.locator('.block [contenteditable]').fill(content)
  await expect.poll(async () => {
    const saved = await page.request.get('/api/v1/notes/' + note.id)
    return (await saved.json()).body[0]?.runs[0].text
  }).toBe(content)
  await page.reload()
  await expect(page.locator('.block [contenteditable]')).toHaveText(content)
})

test('从顶栏搜索并打开真实待办，读取站内通知', async ({ page }) => {
  await login(page)
  const title = '可搜索的待办 ' + randomUUID().slice(0, 8)
  await page.goto('./todos')
  await createFromDrawer(page, /新建待办/, title, '/api/v1/todos')
  const search = page.getByRole('searchbox')
  await search.fill(title)
  await search.press('Enter')
  await page.getByRole('dialog', { name: '搜索结果' }).getByRole('button', { name: title }).click()
  await expect(page.getByRole('dialog', { name: '编辑条目' }).getByLabel('标题')).toHaveValue(title)
  await page.getByRole('dialog', { name: '编辑条目' }).getByRole('button', { name: '关闭' }).click()
  const [response] = await Promise.all([
    page.waitForResponse((item) => item.url().endsWith('/api/v1/notifications')),
    page.getByRole('button', { name: '通知', exact: true }).click(),
  ])
  expect(response.status()).toBe(200)
  await expect(page.getByRole('dialog', { name: '站内通知' })).toBeVisible()
})

test('窄屏和深色偏好下可登录并读取待办', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.emulateMedia({ colorScheme: 'dark' })
  await login(page)
  const [response] = await Promise.all([
    page.waitForResponse((item) => item.url().endsWith('/api/v1/todos')),
    page.goto('./todos'),
  ])
  expect(response.status()).toBe(200)
  await expect(page.getByRole('heading', { name: '待办中心' })).toBeVisible()
})
