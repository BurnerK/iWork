import { expect, test } from '@playwright/test'

for (const width of [390, 1280]) {
  test(`admin saves and reopens search settings at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 840 })
    let settings = { provider: '', instanceUrl: '', revision: 0, hasKey: false }
    await page.route('**/api/**', async (route) => {
      const path = new URL(route.request().url()).pathname
      let data: unknown = { items: [], hasMore: false }
      if (path === '/api/auth/me')
        data = { id: 'admin', displayName: 'Admin', role: 'ADMIN', mustChangePassword: false }
      if (path === '/api/auth/csrf') data = { token: 'csrf' }
      if (path === '/api/admin/search-settings') {
        if (route.request().method() === 'PUT') {
          const change = route.request().postDataJSON()
          expect(change).toEqual({
            provider: 'serper',
            instanceUrl: '',
            revision: 0,
            apiKey: 'test-only',
          })
          expect(route.request().headers()['x-csrf-token']).toBe('csrf')
          settings = { provider: 'serper', instanceUrl: '', revision: 1, hasKey: true }
        }
        data = settings
      }
      await route.fulfill({ json: { success: true, data, error: null } })
    })
    await page.goto('/#/admin-search')
    await expect(page.getByRole('heading', { name: '联网搜索' })).toBeVisible()
    const provider = page.getByLabel('服务商')
    await provider.selectOption('searxng')
    await expect(page.getByLabel('SearXNG 实例地址')).toBeVisible()
    await provider.selectOption('keenable')
    await expect(page.getByLabel('API Key')).not.toHaveAttribute('required', '')
    await provider.selectOption('tavily')
    await expect(page.getByLabel('API Key')).toHaveAttribute('required', '')
    await provider.selectOption('serper')
    await page.getByLabel('API Key').fill('test-only')
    await page.getByRole('button', { name: '保存设置' }).click()
    await expect(page.getByRole('status')).toContainText('设置已保存')
    await page.reload()
    await expect(provider).toHaveValue('serper')
    await expect(page.getByLabel('API Key')).toHaveValue('')
    await expect(page.getByLabel('API Key')).not.toHaveAttribute('required', '')
  })
}
