import { expect, test } from '@playwright/test'

test.beforeEach(async ({ page }) => {
  await page.route('**/api/v1/account-capabilities', (route) =>
    route.fulfill({ json: { registration: true, email: true, phone: true } }))
  await page.route('**/api/v1/account-verifications', (route) =>
    route.fulfill({ status: 202, json: { verificationId: '3fa85f64-5717-4562-b3fc-2c963f66afa6' } }))
})

test('邮箱注册校验两次密码并带回登录用户名', async ({ page }) => {
  await page.route('**/api/v1/accounts', async (route) => {
    expect(route.request().postDataJSON()).toMatchObject({
      username: 'Álice', email: 'person@example.test', code: '012345',
      password: 'synthetic123', confirmPassword: 'synthetic123',
    })
    await route.fulfill({ status: 201, json: { id: '1', username: 'Álice' } })
  })
  await page.goto('./login')
  await page.getByRole('link', { name: '注册账号' }).click()
  await page.getByLabel('邮箱', { exact: true }).fill('person@example.test')
  await page.getByRole('button', { name: '发送验证码' }).click()
  await expect(page.getByRole('status')).toContainText('你将收到验证码')
  await page.getByLabel('验证码').fill('012345')
  await page.getByLabel('用户名', { exact: true }).fill('Álice')
  await page.getByLabel('密码', { exact: true }).fill('synthetic123')
  await page.getByLabel('确认密码').fill('different123')
  await page.getByRole('button', { name: '注册账号' }).click()
  await expect(page.getByRole('alert')).toHaveText('两次密码输入不一致')
  await page.getByLabel('确认密码').fill('synthetic123')
  await page.getByRole('button', { name: '注册账号' }).click()
  await expect(page.getByRole('status')).toHaveText('账号已注册，请登录。')
  await expect(page.getByLabel('用户名', { exact: true })).toHaveValue('Álice')
})

test('使用手机号找回后可选择手机号登录', async ({ page }) => {
  await page.route('**/api/v1/password-resets', async (route) => {
    expect(route.request().postDataJSON()).toMatchObject({
      phone: '13800138000', code: '012345', password: 'synthetic456', confirmPassword: 'synthetic456',
    })
    await route.fulfill({ status: 204 })
  })
  await page.route('**/api/v1/session', async (route) => {
    expect(route.request().postDataJSON()).toEqual({ phone: '13800138000', password: 'synthetic456' })
    await route.fulfill({ status: 401, json: { code: 'AUTH_INVALID' } })
  })
  await page.goto('./login')
  await page.getByRole('link', { name: '忘记密码？' }).click()
  await page.getByLabel('验证方式').selectOption('phone')
  await page.getByLabel('手机号', { exact: true }).fill('13800138000')
  await page.getByRole('button', { name: '发送验证码' }).click()
  await expect(page.getByRole('status')).toContainText('你将收到验证码')
  await page.getByLabel('验证码').fill('012345')
  await page.getByLabel('新密码', { exact: true }).fill('synthetic456')
  await page.getByLabel('确认密码').fill('synthetic456')
  await page.getByRole('button', { name: '重设密码' }).click()
  await expect(page.getByRole('status')).toHaveText('密码已重设，请使用新密码登录。')
  await page.getByLabel('登录方式').selectOption('phone')
  await page.getByLabel('手机号', { exact: true }).fill('13800138000')
  await page.locator('input[autocomplete="current-password"]').fill('synthetic456')
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await expect(page.getByText('账号或密码不正确')).toBeVisible()
})
