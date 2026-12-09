import process from 'node:process'
import { test, expect } from '@playwright/test'

// 冒烟测试：覆盖登录页渲染与未登录时的路由守卫跳转
test('登录页可以正常渲染', async ({ page }) => {
  await page.goto('/login')

  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible()
  await expect(page.getByPlaceholder('请输入登录名')).toBeVisible()
  await expect(page.getByPlaceholder('请输入密码')).toBeVisible()
})

test('未登录访问根路径会跳转到登录页', async ({ page }) => {
  await page.goto('/')

  await expect(page).toHaveURL(/\/login/)
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible()
})

test('未登录直接打开待办时保留回跳地址', async ({ page }) => {
  await page.goto('/todos')

  await expect(page).toHaveURL(/\/login\?redirect=\/todos$/)
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible()
})

if (process.env.VITE_API_MODE === 'mock') {
  test('mock 登录后日历简报正常渲染', async ({ page }) => {
    await page.goto('/login')
    await page.getByPlaceholder('请输入登录名').fill('demo')
    await page.getByPlaceholder('请输入密码').fill('secret')
    await page.getByRole('button', { name: '登录', exact: true }).click()

    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByRole('heading', { name: '我的日程' })).toBeVisible()
    await expect(page.getByRole('heading', { name: '今日日程简报' })).toBeVisible()
    await expect(page.locator('.toast')).toHaveCount(0)
  })
}
