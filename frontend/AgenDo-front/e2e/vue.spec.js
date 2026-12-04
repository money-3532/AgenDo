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
