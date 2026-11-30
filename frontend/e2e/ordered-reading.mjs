import { chromium, expect } from '@playwright/test'

const [port, conversation, model, documentConversation] = process.argv.slice(2)
const origin = 'http://localhost:' + port
const browser = await chromium.launch()
try {
  const context = await browser.newContext({ baseURL: origin })
  const csrf = await (await context.request.get('/api/auth/csrf')).json()
  const login = await context.request.post('/api/auth/login', {
    headers: { 'X-CSRF-TOKEN': csrf.data.token },
    form: { username: 'admin', password: 'Changed-password-16' },
  })
  expect(login.ok()).toBe(true)
  const page = await context.newPage()
  const url = '/#/conversations/' + conversation
  await page.goto(url)
  await page.getByRole('combobox', { name: '模型或智能体（必选）' }).selectOption(model)
  const materials = page.getByRole('button', { name: /^资料/ })
  await materials.click()
  await page.getByLabel(/source\.md/).check()
  await materials.click()
  await page.getByLabel('工作要求（必填）').fill('ordered-reading')
  await page.getByRole('button', { name: '提交任务' }).click()

  const working = (tab) => tab.locator('.tool-card').filter({ hasText: /读取中|正在读取/ })
  await expect(working(page)).toBeVisible()
  const thoughts = page.getByRole('button', { name: /思考过程|已思考/ })
  await thoughts.first().press('Enter')
  await expect(page.getByText('先核对资料', { exact: true })).toBeVisible()
  await thoughts.first().press('Enter')
  const second = await context.newPage()
  await second.goto(url)
  await expect(working(second)).toBeVisible()
  await second.reload()
  await expect(working(second)).toBeVisible()
  process.stdout.write('admit-read\n')

  async function checkParts(tab) {
    await expect(tab.getByRole('button', { name: '暂停回答' })).toBeHidden()
    await expect(tab.getByText('已完成', { exact: true })).toHaveCount(0)
    const reply = tab.getByLabel('助手', { exact: true })
    await expect(reply.locator('.reasoning-text, .markdown-content, .tool-card')).toHaveText([
      '先核对资料',
      '我来读取资料。',
      /source\.md.*读取完成/,
      '已经读完',
      '资料处理已结束，请查看处理结果。',
    ])
  }
  for (const tab of [page, second]) await checkParts(tab)
  await expect(thoughts.first()).toHaveAttribute('aria-expanded', 'false')
  await second.reload()
  await checkParts(second)
  const tasks = await (
    await context.request.get('/api/conversations/' + conversation + '/tasks')
  ).json()
  expect(tasks.data.items).toHaveLength(1)
  const task = '/api/tasks/' + tasks.data.items[0].id
  const parses = await (await context.request.get(task + '/parses')).json()
  expect(parses.data).toHaveLength(1)
  expect(parses.data[0].status).toBe('COMPLETED')
  expect((await (await context.request.get(task + '/calls')).json()).data).toHaveLength(2)

  await page.goto('/#/conversations/' + documentConversation)
  const reply = page.getByLabel('助手', { exact: true })
  await expect(reply).toHaveCount(1)
  await expect(reply.locator('.markdown-content')).toHaveText(['资料已整理。', '可以查看成果。'])
  await expect(reply.locator('.tool-card')).toHaveText([/source\.md.*读取完成/, /文档正文已准备/])
  const artifact = reply.getByRole('button', { name: /资料整理 · 版本 1/ })
  await expect(artifact).toHaveCount(1)
  await artifact.click()
  await expect(page.getByRole('dialog', { name: /文档/ })).toContainText(
    '原始资料包含标题与一段文字'
  )
} finally {
  await browser.close()
}
