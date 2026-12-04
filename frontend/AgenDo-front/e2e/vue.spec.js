import { test, expect } from '@playwright/test'

test('未登录直接打开待办时进入登录页', async ({ page }) => {
  await page.goto('./todos')
  await expect(page).toHaveURL(/\/login\?redirect=\/todos$/)
  await expect(page.getByRole('heading', { name: '欢迎回来' })).toBeVisible()
})
