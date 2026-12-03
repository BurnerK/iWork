import { expect, test } from '@playwright/test'

for (const mode of ['search', 'fetch']) {
  for (const width of [390, 1280]) {
    test(`admin saves and reopens ${mode} settings at ${width}px`, async ({ page }) => {
      await page.setViewportSize({ width, height: 840 })
      let settings = {
        provider: '',
        instanceUrl: '',
        revision: 0,
        hasKey: false,
        internalNetworks: '',
      }
      await page.route('**/api/**', async (route) => {
        const path = new URL(route.request().url()).pathname
        let data: unknown = { items: [], hasMore: false }
        if (path === '/api/auth/me')
          data = { id: 'admin', displayName: 'Admin', role: 'ADMIN', mustChangePassword: false }
        if (path === '/api/auth/csrf') data = { token: 'csrf' }
        if (path === `/api/admin/${mode}-settings`) {
          if (route.request().method() === 'PUT') {
            const change = route.request().postDataJSON()
            expect(change).toEqual({
              provider: mode === 'fetch' ? 'builtin' : 'serper',
              instanceUrl: '',
              revision: 0,
              ...(mode === 'fetch' ? { internalNetworks: '10.23.45.0/24' } : {}),
              apiKey: mode === 'fetch' ? null : 'test-only',
            })
            expect(route.request().headers()['x-csrf-token']).toBe('csrf')
            settings = {
              provider: mode === 'fetch' ? 'builtin' : 'serper',
              instanceUrl: '',
              revision: 1,
              internalNetworks: change.internalNetworks ?? '',
              hasKey: mode === 'search',
            }
          }
          data = settings
        }
        await route.fulfill({ json: { success: true, data, error: null } })
      })
      await page.goto(`/#/admin-${mode}`)
      await expect(
        page.getByRole('heading', { name: mode === 'search' ? '联网搜索' : '网页读取' })
      ).toBeVisible()
      const provider = page.getByLabel('服务商')
      if (mode === 'search') {
        await provider.selectOption('searxng')
        await expect(page.getByLabel('SearXNG 实例地址')).toBeVisible()
      } else {
        await provider.selectOption('firecrawl')
        await expect(page.getByLabel('API Key')).toHaveAttribute('required', '')
      }
      await provider.selectOption('keenable')
      await expect(page.getByLabel('API Key')).not.toHaveAttribute('required', '')
      await provider.selectOption('tavily')
      await expect(page.getByLabel('API Key')).toHaveAttribute('required', '')
      await provider.selectOption(mode === 'fetch' ? 'builtin' : 'serper')
      if (mode === 'fetch') {
        await page.getByLabel('允许访问的内网网段').fill('10.23.45.0/24')
        await expect(page.getByLabel('API Key')).toHaveCount(0)
      } else await page.getByLabel('API Key').fill('test-only')
      await page.getByRole('button', { name: '保存设置' }).click()
      await expect(page.getByRole('status')).toContainText('设置已保存')
      await page.reload()
      await expect(provider).toHaveValue(mode === 'fetch' ? 'builtin' : 'serper')
      if (mode === 'fetch') {
        await expect(page.getByLabel('API Key')).toHaveCount(0)
        await expect(page.getByLabel('允许访问的内网网段')).toHaveValue('10.23.45.0/24')
        return
      }
      await expect(page.getByLabel('API Key')).toHaveValue('')
      await expect(page.getByLabel('API Key')).not.toHaveAttribute('required', '')
    })
  }
}
