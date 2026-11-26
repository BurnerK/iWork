import { expect, test } from '@playwright/test'

test('keeps the login layout while reconnecting after a refresh', async ({ page }) => {
  let checks = 0
  const failedCheck = Promise.withResolvers<void>()
  await page.route('**/api/auth/me', async (route) => {
    if (++checks === 2) {
      await failedCheck.promise
      return route.fulfill({
        status: 503,
        json: { success: false, data: null, error: 'service_unavailable' },
      })
    }
    return route.fulfill({
      status: 401,
      json: { success: false, data: null, error: 'request_failed' },
    })
  })

  await page.goto('/#/login')
  await expect(page.getByLabel('用户名')).toBeVisible()
  const logo = page.getByRole('img', { name: 'iWork' })
  const before = await logo.boundingBox()

  await page.reload({ waitUntil: 'domcontentloaded' })
  const card = page.getByRole('region', { name: '登录 iWork' }).locator('.auth-content')
  try {
    await expect(card.getByText('正在连接…')).toBeVisible()
    await expect(page.getByRole('heading', { name: '连接 iWork' })).toHaveCount(0)
    await expect(logo).toBeVisible()
    expect(await logo.boundingBox()).toEqual(before)
    await expect(page.getByLabel('用户名')).toHaveCount(0)
  } finally {
    failedCheck.resolve()
  }

  await expect(card.getByRole('alert')).toHaveText('服务暂不可用，请稍后重试。')
  await expect(card.getByRole('alert')).toBeFocused()
  await card.getByRole('button', { name: '重试连接' }).click()
  await expect(card.getByLabel('用户名')).toBeVisible()
  expect(await logo.boundingBox()).toEqual(before)
})

test('reveals each password separately during the required password change', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.route('**/api/auth/me', (route) =>
    route.fulfill({
      json: {
        success: true,
        data: { id: 'alice', displayName: 'Alice', role: 'USER', mustChangePassword: true },
        error: null,
      },
    })
  )
  await page.route('**/api/auth/csrf', (route) =>
    route.fulfill({ json: { success: true, data: { token: 'test-token' }, error: null } })
  )
  await page.route('**/api/auth/password', (route) => {
    expect(route.request().postDataJSON()).toEqual({
      currentPassword: 'Temporary-password-11',
      newPassword: 'Changed-password-11',
    })
    return route.fulfill({ status: 204 })
  })

  await page.goto('/#/conversations')
  await expect(page).toHaveURL(/#\/password$/)
  await expect(page.getByRole('img', { name: 'iWork' })).toBeVisible()
  await expect(page.getByText('首次登录，请设置新密码。')).toBeVisible()
  await expect(page.getByRole('link', { name: '返回工作台' })).toHaveCount(0)
  const heading = page.getByRole('heading', { name: '修改密码' })
  await expect(heading).toBeFocused()
  await expect(heading).toHaveCSS('outline-style', 'none')
  await page.reload()

  const current = page.getByLabel('当前密码', { exact: true })
  const next = page.getByLabel('新密码', { exact: true })
  await expect(current).toHaveAttribute('type', 'password')
  await expect(next).toHaveAttribute('type', 'password')
  await expect(heading).not.toBeFocused()
  await current.fill('Temporary-password-11')
  await next.fill('Changed-password-中')
  await page.getByRole('button', { name: '保存新密码' }).click()
  await expect(page.getByRole('alert')).toHaveText(/不得包含汉字/)
  await next.fill('Changed-password-11')
  await current.focus()
  await page.keyboard.press('Tab')
  await expect(page.getByRole('button', { name: '显示当前密码' })).toBeFocused()
  await page.keyboard.press('Space')
  await expect(current).toHaveAttribute('type', 'text')
  await expect(next).toHaveAttribute('type', 'password')
  await page.keyboard.press('Space')
  await page.getByRole('button', { name: '显示新密码' }).click()
  await expect(current).toHaveAttribute('type', 'password')
  await expect(next).toHaveAttribute('type', 'text')
  await expect(next).toHaveAccessibleDescription(
    '至少 12 个字符，不得包含汉字。只用英文字母、数字和常用符号时，最多 72 个字符。'
  )
  await page.getByRole('button', { name: '保存新密码' }).click()
  await expect(page).toHaveURL(/#\/login$/)
  await expect(page.getByRole('status').filter({ hasText: '密码已更新' })).toBeVisible()
})
