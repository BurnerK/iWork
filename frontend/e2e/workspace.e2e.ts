import { emptyTaskPage } from '../src/testResponse'
import { expect, test, type Page, type Route } from '@playwright/test'

const emptyPage = { items: [], hasMore: false }
const user = { id: 'alice', displayName: 'Alice', role: 'USER', mustChangePassword: false }
const conversation = {
  id: 'first',
  title: '工作会话',
  updatedAt: '2026-11-18T00:00:00Z',
  projectId: null,
}
const envelope = (data: unknown) => ({ success: true, data, error: null })

function submittedRun(route: Route) {
  const { threadId, runId, messages, forwardedProps } = route.request().postDataJSON()
  expect(route.request().method()).toBe('POST')
  expect(route.request().headers()['x-csrf-token']).toBe('test-token')
  expect(threadId).toBe('first')
  expect(messages).toEqual([{ id: runId, role: 'user', content: expect.any(String) }])
  return { ...forwardedProps, requestId: runId, message: messages[0].content }
}

async function receipt(route: Route, id: string, status: string) {
  const { runId, threadId } = route.request().postDataJSON()
  const frames = [
    { type: 'RUN_STARTED', threadId, runId },
    { type: 'CUSTOM', name: 'iwork.task', value: { id, requestId: runId, status } },
  ]
  await route.fulfill({
    contentType: 'text/event-stream',
    body: frames.map((event) => `data: ${JSON.stringify(event)}\n\n`).join(''),
  })
}

async function expectComposerLayout(page: Page) {
  const [card, message, tools, target, send] = await Promise.all(
    [
      '.task-composer',
      '#task-message',
      '.composer-material-toggle',
      '#task-model',
      '.composer-send',
    ].map(async (selector) => (await page.locator(selector).boundingBox())!)
  )
  expect(message.y + message.height).toBeLessThanOrEqual(tools.y)
  expect(send.y).toBe(tools.y)
  expect(tools.x + tools.width).toBeLessThanOrEqual(target.x)
  expect(target.x + target.width).toBeLessThanOrEqual(send.x)
  expect(send.x + send.width).toBeLessThanOrEqual(card.x + card.width)
  expect(send.x + send.width).toBeLessThanOrEqual(page.viewportSize()!.width)
  expect(send.width).toBe(send.height)
}

test('dismisses the account menu while preserving selection in conversation content', async ({
  page,
}) => {
  await page.route('**/api/**', (route) => {
    const path = new URL(route.request().url()).pathname
    const responses: Record<string, unknown> = {
      '/api/auth/me': user,
      '/api/conversations/first': conversation,
      '/api/conversations/first/tasks': emptyTaskPage,
      '/api/conversations/first/messages': {
        items: [{ id: 1, taskId: 'first-task', role: 'user', content: 'Copyable' }],
        hasMore: false,
      },
      '/api/models': [],
    }
    return route.fulfill({ json: envelope(responses[path] ?? emptyPage) })
  })

  await page.goto('/#/conversations/first')
  const message = page.getByText('Copyable', { exact: true })
  await expect(message).toBeVisible()
  const avatar = page.getByLabel('账户设置 · Alice')
  const menu = page.locator('.account-menu')
  const password = menu.getByRole('link', { name: '修改密码' })
  await avatar.click()
  await expect(menu).toBeVisible()
  await menu.getByText('Alice', { exact: true }).dblclick()
  await expect(menu).toBeVisible()
  expect(await page.evaluate(() => getSelection()?.toString())).toBe('')
  await password.hover()
  const radius = await avatar.evaluate((el) => getComputedStyle(el).borderRadius)
  await expect(password).toHaveCSS('border-radius', radius)
  await expect(menu.getByRole('button', { name: '退出登录' })).toHaveCSS('border-radius', radius)
  await expect(page.getByRole('link', { name: '新建会话' })).toHaveCSS('user-select', 'none')
  await password.focus()
  await page.keyboard.press('Escape')
  await expect(menu).toBeHidden()
  await expect(avatar).toBeFocused()
  await avatar.press('Enter')
  await expect(menu).toHaveCSS('animation-name', 'fade-up')
  await message.dblclick()
  await expect(menu).toBeHidden()
  expect(await page.evaluate(() => getSelection()?.toString())).toBe('Copyable')
  await expect(page.locator('#task-message')).toHaveCSS('user-select', 'text')
})

test('queues consecutive follow-ups and switches between pause and send', async ({ page }) => {
  const submissions: {
    requestId: string
    message: string
    outputMode: string
    materialIds: string[]
  }[] = []
  let queuedItems: { id: string; summary: string }[] = []
  let running = true
  await page.route('**/api/**', async (route) => {
    const request = route.request()
    const { pathname: path, searchParams } = new URL(request.url())
    let data: unknown = emptyPage
    if (path === '/api/auth/me') data = user
    if (path === '/api/auth/csrf') data = { token: 'test-token' }
    if (path === '/api/models') data = [{ id: 'model', name: '测试模型' }]
    if (path === '/api/materials') data = { id: 'source', name: '参考资料.txt', byteSize: 3 }
    if (path === '/api/conversations/first') data = conversation
    if (path === '/api/conversations/first/messages')
      data = {
        items: Number(searchParams.get('after'))
          ? []
          : [{ id: 1, taskId: 'running', role: 'user', content: '先写一份周报' }],
        hasMore: false,
      }
    if (path === '/api/tasks/running/ag-ui') {
      const run = { threadId: 'first', runId: 'request' }
      const frames = [
        { ...run, type: 'RUN_STARTED' },
        { ...run, type: 'TEXT_MESSAGE_START', messageId: 'reply', role: 'assistant' },
        { ...run, type: 'TEXT_MESSAGE_CONTENT', messageId: 'reply', delta: '第一段。' },
        { ...run, type: 'TEXT_MESSAGE_CONTENT', messageId: 'reply', delta: '第二段。' },
      ]
      return route.fulfill({
        contentType: 'text/event-stream',
        body: frames.map((event) => `data: ${JSON.stringify(event)}\n\n`).join(''),
      })
    }
    if (path === '/api/conversations/first/ag-ui') {
      submissions.push(submittedRun(route))
      const id = `queued-${submissions.length}`
      queuedItems.push({ id, summary: submissions.at(-1)!.message })
      if (submissions.length === 1) return route.abort()
      return receipt(route, id, 'QUEUED')
    }
    if (path === '/api/conversations/first/tasks') {
      data = {
        items: [
          {
            id: 'running',
            requestId: 'request',
            status: running ? 'RUNNING' : 'PAUSED',
            executionState: running ? 'RUNNING' : 'STOPPED',
          },
        ],
        hasMore: false,
        queuedCount: queuedItems.length,
        queuedItems,
        queuePaused: !running,
        queuePauseVersion: running ? 0 : 1,
        confirmedRequestId:
          submissions.find(({ requestId }) => requestId === searchParams.get('requestId'))
            ?.requestId ?? null,
      }
    }
    if (path === '/api/conversations/first/tasks/queue/queued-2') {
      expect(request.method()).toBe('DELETE')
      queuedItems = queuedItems.filter(({ id }) => id !== 'queued-2')
      return route.fulfill({ status: 204 })
    }
    if (path === '/api/tasks/running/pause') {
      expect(request.method()).toBe('POST')
      running = false
      data = { id: 'running', requestId: 'request', status: 'PAUSED', executionState: 'STOPPED' }
    }
    await route.fulfill({ json: envelope(data) })
  })
  await page.goto('/#/conversations/first')
  const composer = page.locator('.task-composer')
  const message = page.locator('#task-message')
  const pause = composer.getByRole('button', { name: '暂停回答' })
  const send = composer.getByRole('button', { name: '提交任务' })
  await expect(pause).toBeEnabled()
  await expect(page.getByText('第一段。第二段。', { exact: true })).toBeVisible()
  await page.locator('#task-model').selectOption('model')
  await expectComposerLayout(page)
  await expect(message).toBeEditable()
  await page
    .getByLabel('选择文件')
    .setInputFiles({ name: '参考资料.txt', mimeType: 'text/plain', buffer: Buffer.from('abc') })
  await expect(page.getByText('参考资料.txt')).toBeVisible()
  await message.fill('草稿')
  await expect(send).toBeEnabled()
  await expect(send).toHaveCSS('padding', '0px')
  await message.clear()
  await expect(pause).toBeEnabled()
  await message.fill('第一条追问')
  await send.click()
  await expect(message).toBeEmpty()
  await expect(pause).toBeEnabled()
  const queue = composer.locator('.composer-queue')
  const summary = queue.locator('summary')
  await expect(summary).toHaveText('1 条待发送 · 第一条追问')
  await message.fill('第二条追问')
  await message.press('Enter')
  await expect(message).toBeEmpty()
  await expect(pause).toBeEnabled()
  expect(submissions).toMatchObject([
    { message: '第一条追问', outputMode: 'TEXT', materialIds: ['source'] },
    { message: '第二条追问', outputMode: 'TEXT', materialIds: [] },
  ])
  expect(submissions[0]!.requestId).not.toBe(submissions[1]!.requestId)
  await message.fill('第三条追问')
  await send.click()
  await expect(message).toBeEmpty()
  await pause.click()
  await expect(composer.getByText('队列已暂停')).toBeVisible()
  await expect(summary).toContainText('3 条待发送')
  await expect(summary).toContainText('第一条追问')
  await expect(queue.getByRole('listitem')).toHaveCount(0)
  await summary.press('Enter')
  await expect(queue.getByRole('listitem')).toHaveText(['第一条追问', '第二条追问', '第三条追问'])

  const draft = '  草稿保留\n下一行  '
  await message.fill(draft)
  await queue.getByRole('button', { name: '移除第 2 条待发送消息：第二条追问' }).click()
  await expect(queue.getByRole('listitem')).toHaveText(['第一条追问', '第三条追问'])
  await expect(message).toHaveValue(draft)
  await page.reload()
  await expect(composer.getByText('队列已暂停')).toBeVisible()
  await expect(summary).toContainText('2 条待发送')
  await summary.click()
  await expect(queue.getByRole('listitem')).toHaveText(['第一条追问', '第三条追问'])
})

for (const confirmByPolling of [false, true]) {
  test(`recovers the first send after a lost response (polling=${confirmByPolling})`, async ({
    page,
  }) => {
    let created = 0
    const submissions: {
      requestId: string
      materialIds: string[]
      outputMode: string
      message: string
      modelId: string
    }[] = []
    const accepted: { id: string; status: string; executionState: string; requestId: string }[] = []
    let showAccepted = confirmByPolling
    const replies = [{ id: 1, taskId: 'task-1', role: 'assistant', content: '资料已整理。' }]
    await page.route('**/api/**', async (route) => {
      const request = route.request()
      const { pathname: path, searchParams } = new URL(request.url())
      let data: unknown = emptyPage
      let status = 200
      if (path === '/api/auth/me') data = user
      if (path === '/api/auth/csrf') data = { token: 'test-token' }
      if (path === '/api/models') data = [{ id: 'model', name: '测试模型' }]
      if (path === '/api/materials' && submissions.length === 0)
        data = { id: 'source', name: 'source.md', byteSize: 12 }
      if (path === '/api/conversations/first') data = conversation
      if (path === '/api/conversations' && request.method() === 'POST') {
        created++
        data = conversation
        status = 201
      }
      if (path === '/api/conversations/first/tasks' && request.method() === 'GET')
        data = { ...emptyTaskPage, items: showAccepted ? accepted : [], hasMore: false }
      if (path === '/api/conversations/first/messages')
        data = {
          items: showAccepted && searchParams.get('after') === '0' ? replies : [],
          hasMore: false,
        }
      if (path === '/api/conversations/first/ag-ui') {
        const submitted = submittedRun(route)
        submissions.push(submitted)
        const existing = accepted.find((task) => task.requestId === submitted.requestId)
        const task = existing ?? {
          id: `task-${submissions.length}`,
          status: 'COMPLETED',
          executionState: 'STOPPED',
          requestId: submitted.requestId,
        }
        if (!existing) accepted.push(task)
        if (submissions.length === 1) {
          return route.abort()
        }
        showAccepted = true
        return receipt(route, task.id, task.status)
      }
      await route.fulfill({ status, json: envelope(data) })
    })
    await page.goto('/#/conversations')
    const heading = page.getByRole('heading', { name: '新会话' })
    await expect(heading).toBeFocused()
    await expect(heading).toHaveCSS('outline-style', 'none')
    await page.keyboard.press('Tab')
    await expect(page.getByRole('link', { name: '个人会话' })).toBeFocused()
    await expect(page.getByRole('link', { name: '个人会话' })).toHaveCSS('outline-style', 'solid')
    await page.locator('#task-model').selectOption('model')
    await expectComposerLayout(page)
    const tools = page.getByRole('button', { name: '上传文件' })
    const chooser = page.waitForEvent('filechooser')
    await tools.press('Enter')
    await (
      await chooser
    ).setFiles({ name: 'source.md', mimeType: 'text/markdown', buffer: Buffer.from('# source') })
    await expect(page.getByRole('list', { name: '已选资料' }).getByText('source.md')).toBeVisible()
    const message = page.locator('#task-message')
    await message.hover()
    const placeholderStyle = () =>
      message.evaluate((field) => {
        const { color, opacity } = getComputedStyle(field, '::placeholder')
        return { color, opacity }
      })
    expect(await placeholderStyle()).toEqual({ color: 'rgb(33, 33, 33)', opacity: '0.62' })
    await message.click()
    expect(await placeholderStyle()).toEqual({ color: 'rgb(33, 33, 33)', opacity: '0.62' })
    await expect(message).toHaveCSS('resize', 'none')
    const emptyHeight = await message.evaluate((field) => field.offsetHeight)
    await message.fill('第一行\n第二行\n第三行\n第四行')
    expect(await message.evaluate((field) => field.offsetHeight)).toBeGreaterThan(emptyHeight)
    await message.fill('多行内容\n'.repeat(20))
    expect(await message.evaluate((field) => field.scrollHeight)).toBeGreaterThan(
      await message.evaluate((field) => field.clientHeight)
    )
    await message.fill('整理资料')
    expect(await message.evaluate((field) => field.offsetHeight)).toBe(emptyHeight)
    await expect(message).toHaveCSS('outline-style', 'none')
    await expect(message).toHaveCSS('border-top-color', 'rgba(0, 0, 0, 0)')
    const send = page.getByRole('button', { name: '提交任务' })
    if (!confirmByPolling) {
      const railLink = page.getByRole('link', { name: '个人会话' })
      await expect(railLink).toHaveCSS('background-color', 'rgb(229, 231, 235)')
      await railLink.hover()
      await expect(railLink).toHaveCSS('background-color', 'rgb(242, 242, 242)')
      await expect(railLink).toHaveCSS('width', '40px')
      await expect(railLink).toHaveCSS('height', '40px')
      await expect(railLink).toHaveCSS('border-radius', '8px')
      await tools.hover()
      await expect(tools).toHaveCSS('background-color', 'rgb(242, 242, 242)')
      await expect(tools).toHaveCSS('color', 'rgb(33, 33, 33)')
      const toggle = page.getByRole('button', { name: '切换导航' })
      await toggle.hover()
      await expect(toggle).toHaveCSS('background-color', 'rgba(0, 0, 0, 0)')
      await expect(toggle.locator('.workspace-toggle-icon')).toHaveCSS('opacity', '1')
      await send.hover()
      await expect(send).toHaveCSS('background-color', 'rgb(51, 51, 55)')
      await expect(send).toHaveCSS('color', 'rgb(255, 255, 255)')
      await expect(send.locator('img')).toHaveCSS('filter', 'invert(1)')
    }
    await send.click()
    await expect(page.getByRole('button', { name: '重试确认' })).toBeVisible()

    if (!confirmByPolling) {
      await page.reload()
      await expect(page).toHaveURL(/#\/conversations\/first$/)
      await expect(page.locator('#task-message')).toHaveValue('整理资料')
      await expect(
        page.getByRole('list', { name: '已选资料' }).getByText('source.md')
      ).toBeVisible()
      await page.getByRole('button', { name: '重试确认' }).click()
      await expect.poll(() => submissions.length).toBe(2)
      expect(submissions[1]).toEqual(submissions[0])
    }

    await expect(page).toHaveURL(/#\/conversations\/first$/)
    await expect(page.getByText('资料已整理。')).toBeVisible()
    expect(accepted).toHaveLength(1)
    await expect(page.locator('#task-message')).toHaveValue('')
    await page.locator('#task-model').selectOption('model')
    await message.fill('单独处理')
    await message.press('Shift+Enter')
    await page.keyboard.insertText('后续要求')
    await expect(message).toHaveValue('单独处理\n后续要求')
    for (const ime of [{ isComposing: true }, { keyCode: 229 }]) {
      expect(
        await message.evaluate(
          (field, options) =>
            field.dispatchEvent(
              new KeyboardEvent('keydown', {
                key: 'Enter',
                cancelable: true,
                bubbles: true,
                ...options,
              })
            ),
          ime
        )
      ).toBe(true)
    }
    await message.press('Enter')
    await expect.poll(() => submissions.length).toBe(confirmByPolling ? 2 : 3)
    expect(created).toBe(1)
    expect(submissions[0]?.materialIds).toEqual(['source'])
    expect(submissions[0]?.outputMode).toBe('TEXT')
    expect(submissions[0]).toMatchObject({ message: '整理资料', modelId: 'model' })
    expect(submissions.at(-1)).toMatchObject({
      message: '单独处理\n后续要求',
      modelId: 'model',
      outputMode: 'TEXT',
    })
    expect(submissions.at(-1)?.materialIds).toEqual([])
    expect(submissions.at(-1)?.requestId).not.toBe(submissions[0]?.requestId)
  })
}

test.describe('touch composer', () => {
  test.use({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true })

  test('reviews selected files and sends a multiline draft with the button', async ({ page }) => {
    const projectConversation = { ...conversation, projectId: 'project' }
    const submissions: unknown[] = []
    const upload = { id: 'upload', name: 'upload.md', byteSize: 12 }
    const projectMaterial = { id: 'reference', name: 'project.md', byteSize: 12 }
    const version = {
      id: 'document',
      taskId: 'earlier',
      versionId: 'source-version',
      versionNumber: 2,
      title: '原始方案',
      byteSize: 12,
      markdown: '# 原始方案',
    }
    await page.route('**/api/**', async (route) => {
      const request = route.request()
      const path = new URL(request.url()).pathname
      let data: unknown = emptyPage
      if (path === '/api/auth/me') data = user
      if (path === '/api/auth/csrf') data = { token: 'test-token' }
      if (path === '/api/models') data = [{ id: 'model', name: '很长的模型名称'.repeat(20) }]
      if (path === '/api/conversations/first/tasks') data = emptyTaskPage
      if (path === '/api/conversations/first') data = projectConversation
      if (path === '/api/document-versions/source-version') data = version
      if (path === '/api/projects/project/materials')
        data = { items: [projectMaterial], hasMore: false }
      if (path === '/api/materials')
        data = request.method() === 'POST' ? upload : { items: [upload], hasMore: false }
      if (path === '/api/conversations/first/ag-ui') {
        submissions.push(submittedRun(route))
        return receipt(route, 'sent', 'RUNNING')
      }
      await route.fulfill({ json: envelope(data) })
    })
    await page.goto('/#/conversations/first?version=source-version')
    await expect(page.getByText('项目归属', { exact: true })).toHaveCount(0)
    const composer = page.locator('.task-composer')
    const message = page.getByRole('textbox', { name: '工作要求（必填）' })
    const tools = page.getByRole('button', { name: '上传文件' })
    const target = page.getByRole('combobox', { name: '模型或智能体（必选）' })
    const send = page.getByRole('button', { name: '提交任务' })
    await target.selectOption('model')
    await expectComposerLayout(page)
    const initialHeight = (await message.boundingBox())!.height

    await page.getByLabel('选择文件').setInputFiles({
      name: upload.name,
      mimeType: 'text/markdown',
      buffer: Buffer.from('# 新资料'),
    })
    const selected = page.getByRole('list', { name: '已选资料' })
    await expect(selected.getByText('upload.md')).toBeVisible()
    await expect(composer.getByText('基于《原始方案》版本 2 修改。')).toBeVisible()

    await message.fill('多行工作要求\n'.repeat(12))
    expect((await message.boundingBox())!.height).toBeGreaterThan(initialHeight)
    await message.fill('第一行')
    expect((await message.boundingBox())!.height).toBe(initialHeight)
    await message.press('End')
    await message.press('Enter')
    await page.keyboard.insertText('第二行')
    await expect(message).toHaveValue('第一行\n第二行')
    expect(submissions).toHaveLength(0)
    await send.tap()
    await expect(message).toHaveValue('')
    expect(submissions).toEqual([
      expect.objectContaining({
        message: '第一行\n第二行',
        modelId: 'model',
        materialIds: ['upload'],
        outputMode: 'DOCUMENT',
        baseVersionId: 'source-version',
      }),
    ])
  })
})

for (const width of [390, 1280]) {
  test(`renders the model form and management titles at ${width}px`, async ({ page }) => {
    await page.setViewportSize({ width, height: 850 })
    const catalogue: object[] = []
    const updates: { baseUrl: string; apiKey: string }[] = []
    await page.route('**/api/**', async (route) => {
      const path = new URL(route.request().url()).pathname
      if (path === '/api/admin/models' && route.request().method() === 'POST') {
        const { apiKey, ...model } = route.request().postDataJSON()
        expect(apiKey).toBe('synthetic-browser-key')
        catalogue.push({ ...model, id: 'writer', apiKeyConfigured: true })
        await route.fulfill({ status: 201, json: envelope(catalogue[0]) })
        return
      }
      if (path === '/api/admin/models/writer' && route.request().method() === 'PUT') {
        const { apiKey, ...model } = route.request().postDataJSON()
        updates.push({ baseUrl: model.baseUrl, apiKey })
        catalogue[0] = { ...model, id: 'writer', apiKeyConfigured: true }
        await route.fulfill({ json: envelope(catalogue[0]) })
        return
      }
      const responses: Record<string, unknown> = {
        '/api/auth/me': { ...user, role: 'ADMIN' },
        '/api/auth/csrf': { token: 'test-token' },
        '/api/admin/models': catalogue,
        '/api/admin/model-settings': { currency: 'CNY', locked: false },
      }
      await route.fulfill({ json: envelope(responses[path] ?? emptyPage) })
    })
    await page.goto('/#/admin-models')
    const title = page.locator('.workspace-topbar h1')
    await expect(title).toHaveText('模型管理')
    if (width === 390) {
      const menu = page.getByRole('button', { name: '打开导航', includeHidden: true })
      await menu.click()
      await expect(menu).toHaveAttribute('aria-expanded', 'true')
      await page.getByRole('button', { name: '关闭导航' }).click()
      await expect(menu).toHaveAttribute('aria-expanded', 'false')
    }
    await expect(page.getByText('尚未添加模型')).toBeVisible()
    await expect(page.getByRole('heading', { name: '模型目录' })).toHaveCSS('font-size', '16px')
    await page.getByRole('button', { name: '添加模型' }).click()
    const field = page.getByLabel('显示名称')
    await field.fill('审查回归')
    expect((await field.boundingBox())?.width).toBeGreaterThan(50)
    await page.getByLabel('服务地址').fill('https://models.example.test/v1')
    await page.getByLabel('上游模型标识').fill('writer')
    await page.getByLabel('获准上下文窗口').fill('8192')
    const key = page.getByLabel('供应商 API Key', { exact: false })
    await expect(key).toHaveAttribute('type', 'password')
    await page.getByRole('button', { name: '保存模型' }).click()
    await expect(key).toBeFocused()
    expect(catalogue).toHaveLength(0)
    await key.fill('synthetic-browser-key')
    await page.getByRole('button', { name: '保存模型' }).click()
    await expect(page.getByText('API Key 已设置')).toBeVisible()
    await expect(key).toHaveCount(0)
    await expect(page.locator('body')).not.toContainText('synthetic-browser-key')
    const edit = page.getByRole('button', { name: '编辑 审查回归' })
    const save = page.getByRole('button', { name: '保存模型' })
    await edit.click()
    await expect(key).toHaveValue('')
    await expect(key).toHaveAccessibleDescription(/已设置/)
    await page.getByLabel('服务地址').fill('https://other.example.test/v1')
    await save.click()
    await expect(edit).toBeVisible()
    await edit.click()
    await expect(key).toHaveValue('')
    await key.fill('synthetic-rotated-key')
    await save.click()
    await expect(edit).toBeVisible()
    expect(updates).toEqual([
      { baseUrl: 'https://other.example.test/v1', apiKey: '' },
      { baseUrl: 'https://other.example.test/v1', apiKey: 'synthetic-rotated-key' },
    ])
    await page.getByRole('button', { name: '用户授权与额度', exact: true }).click()
    await page.getByRole('button', { name: '实例币种', exact: true }).focus()
    await page.keyboard.press('Tab')
    const userSelect = page.getByLabel('用户（必选）')
    await expect(userSelect).toBeFocused()
    await expect(userSelect).toHaveCSS('border-top-color', 'rgba(0, 0, 0, 0)')
    await expect(userSelect).toHaveCSS('outline-style', 'solid')
    await expect(userSelect).toHaveCSS('outline-width', '2px')
    await expect(userSelect).toHaveCSS('outline-offset', '-1px')
    await expect(userSelect).toHaveCSS('box-shadow', 'none')
    await page.goto('/#/admin-diagnostics')
    await expect(title).toHaveText('运行诊断')
    await page.goto('/#/admin')
    await expect(title).toHaveText('用户管理')
  })
}

test('opens and revises a task version outside the current document page', async ({ page }) => {
  let failFirstPreview = true
  const oldVersion = {
    id: 'artifact',
    taskId: 'task',
    versionId: 'old-version',
    versionNumber: 1,
    title: '早期成果',
    byteSize: 21,
    markdown: '# 早期正文',
  }
  await page.route('**/api/**', async (route) => {
    const path = new URL(route.request().url()).pathname
    if (path === '/api/document-versions/old-version' && failFirstPreview) {
      failFirstPreview = false
      await route.fulfill({
        status: 503,
        json: { success: false, data: null, error: 'service_unavailable' },
      })
      return
    }
    const data =
      path === '/api/auth/me'
        ? user
        : path === '/api/conversations/first'
          ? conversation
          : path === '/api/models'
            ? [{ id: 'model', name: '测试模型' }]
            : path.endsWith('/tasks')
              ? {
                  ...emptyTaskPage,
                  items: [
                    {
                      id: 'task',
                      status: 'COMPLETED',
                      executionState: 'STOPPED',
                      requestId: 'old-request',
                      publishedVersion: oldVersion,
                    },
                  ],
                  hasMore: false,
                }
              : path === '/api/document-versions/old-version'
                ? oldVersion
                : emptyPage
    await route.fulfill({ json: envelope(data) })
  })
  await page.goto('/#/conversations/first')
  const card = page.getByRole('button', { name: '早期成果 · 版本 1' })
  await card.click()
  await expect(page.getByRole('alert')).toBeVisible()
  await card.click()
  const preview = page.getByRole('dialog', { name: '文档预览' })
  await expect(preview.getByText('早期正文')).toBeVisible()
  await expect(preview.getByRole('link', { name: '下载 .md' })).toHaveAttribute(
    'href',
    '/api/document-versions/old-version/content'
  )
  await preview.getByRole('button', { name: '基于此版本修改' }).click()
  await expect(page.getByText('基于《早期成果》版本 1 修改。')).toBeVisible()
})

for (const width of [390, 1280]) {
  test(`reads the first of two weekly reports and returns to the conversation at ${width}px`, async ({
    page,
  }) => {
    await page.setViewportSize({ width, height: 700 })
    const tasks: Record<string, unknown>[] = []
    const replies: {
      id: number
      taskId: string
      role: string
      content: string
      publishedVersion?: (typeof versions)[number]
    }[] = []
    const versions = [1, 2].map((number) => ({
      id: 'weekly-report',
      taskId: `report-task-${number}`,
      versionId: `report-version-${number}`,
      versionNumber: number,
      title: '项目周报',
      byteSize: 48,
      markdown: number === 1 ? '# 初稿正文：完成需求梳理' : '# 修订正文：增加上线进度',
    }))
    await page.route('**/api/**', async (route) => {
      const request = route.request()
      const { pathname, searchParams } = new URL(request.url())
      let data: unknown = emptyPage
      if (pathname === '/api/auth/me') data = user
      if (pathname === '/api/auth/csrf') data = { token: 'test-token' }
      if (pathname === '/api/models') data = [{ id: 'model', name: '测试模型' }]
      if (pathname === '/api/conversations/first') data = conversation
      if (pathname === '/api/conversations/first/ag-ui') {
        const submitted = submittedRun(route)
        const version = versions[tasks.length]!
        expect(submitted.outputMode).toBe(tasks.length ? 'DOCUMENT' : 'TEXT')
        expect(submitted.baseVersionId).toBe(tasks.length ? versions[0]!.versionId : undefined)
        const task = {
          id: version.taskId,
          requestId: submitted.requestId,
          status: 'COMPLETED',
          executionState: 'STOPPED',
          outputMode: 'DOCUMENT',
          publishedVersion: version,
        }
        tasks.unshift(task)
        replies.push(
          { id: replies.length + 1, taskId: task.id, role: 'user', content: submitted.message },
          {
            id: replies.length + 2,
            taskId: task.id,
            role: 'assistant',
            content: version.versionNumber === 1 ? '已整理本周完成事项。' : '已补充上线进度。',
            publishedVersion: version,
          }
        )
        return receipt(route, task.id, task.status)
      }
      if (pathname === '/api/conversations/first/tasks')
        data = { ...emptyTaskPage, items: tasks.slice(0, 1), hasMore: tasks.length > 1 }
      if (pathname === '/api/conversations/first/messages') {
        data = {
          items: replies.filter((reply) => reply.id > Number(searchParams.get('after'))),
          hasMore: false,
        }
      }
      if (pathname === '/api/conversations/first/documents') {
        data = { items: versions.slice(0, tasks.length).reverse(), hasMore: false }
      }
      const version = versions.find(
        (entry) => pathname === `/api/document-versions/${entry.versionId}`
      )
      if (version) data = version
      await route.fulfill({ json: envelope(data) })
    })

    await page.goto('/#/conversations/first')
    const draft = page.getByRole('textbox', { name: '工作要求（必填）' })
    const send = page.getByRole('button', { name: '提交任务' })
    const dialog = page.getByRole('dialog', { name: '文档预览' })
    const firstReply = page
      .locator('[aria-label="助手"]')
      .filter({ hasText: '已整理本周完成事项。' })
    const firstCard = firstReply.getByRole('button', { name: '项目周报 · 版本 1' })
    await page.locator('#task-model').selectOption('model')
    await draft.fill(`生成项目周报。\n${'本周事项。\n'.repeat(28)}`)
    await send.click()

    await firstCard.click()
    await dialog.getByRole('button', { name: '基于此版本修改' }).click()
    await draft.fill(`修订项目周报，增加上线进度。\n${'补充背景。\n'.repeat(40)}`)
    await send.click()
    const secondReply = page.locator('[aria-label="助手"]').filter({ hasText: '已补充上线进度。' })
    await expect(secondReply.getByRole('button', { name: '项目周报 · 版本 2' })).toBeVisible()

    await page.reload()
    await draft.fill('下次还要补充的问题')
    await firstCard.scrollIntoViewIfNeeded()
    await firstCard.focus()
    const thread = page.getByLabel('会话消息', { exact: true })
    const readingPosition = await thread.evaluate((el) => el.scrollTop)
    expect(readingPosition).toBeGreaterThan(0)
    expect(
      await thread.evaluate((el) => el.scrollHeight - el.clientHeight - el.scrollTop)
    ).toBeGreaterThan(32)
    await firstCard.press('Enter')
    await expect(dialog.getByRole('heading', { name: '项目周报 · 版本 1' })).toBeVisible()
    await expect(dialog.getByRole('heading', { name: '初稿正文：完成需求梳理' })).toBeVisible()
    await expect(dialog.getByText('修订正文：增加上线进度')).toHaveCount(0)
    const bounds = (await dialog.boundingBox())!
    expect(bounds.x + bounds.width).toBe(width)
    expect(bounds.x).toBe(width === 390 ? 0 : width - 640)
    expect(bounds.y).toBe(0)
    expect(bounds.height).toBe(700)
    await dialog.getByRole('button', { name: '关闭预览' }).click()
    await expect(dialog).toBeHidden()
    await expect(firstCard).toBeFocused()
    await expect(draft).toHaveValue('下次还要补充的问题')
    expect(await thread.evaluate((el) => el.scrollTop)).toBe(readingPosition)

    await page.getByText('浏览文档版本', { exact: true }).click()
    const secondVersion = page.getByRole('listitem').filter({ hasText: '项目周报 · 版本 2' })
    await secondVersion.getByRole('button', { name: '预览文档' }).click()
    await expect(dialog.getByRole('heading', { name: '修订正文：增加上线进度' })).toBeVisible()
  })
}

test('context ring follows the latest call across drafts, model changes and reloads', async ({
  page,
}) => {
  await page.setViewportSize({ width: 375, height: 740 })
  await page.addInitScript(() => {
    window.EventSource = class extends EventTarget {
      onUsage = (event: CustomEvent) =>
        this.dispatchEvent(
          new MessageEvent('message', {
            data: JSON.stringify({
              type: 'CUSTOM',
              name: 'iwork.context_usage',
              value: event.detail,
            }),
          })
        )
      constructor() {
        super()
        window.addEventListener('test-usage', this.onUsage)
      }
      close() {
        window.removeEventListener('test-usage', this.onUsage)
      }
    } as unknown as typeof EventSource
  })
  const call = {
    callId: 'call-1',
    model: 'writer',
    sentMicros: 1,
    updatedMicros: 1,
    outputEstimated: true,
    outputTokens: 0,
    window: 10000,
    inputTokens: 2500 as number | null,
    breakdown: { system: 100, definitions: 200, conversation: 400, tools: 1700, summary: 100 },
  }
  let contextUsage: typeof call | null = null
  await page.route('**/api/**', (route) => {
    const responses: Record<string, unknown> = {
      '/api/auth/me': user,
      '/api/models': [
        { id: 'writer', name: 'Writer' },
        { id: 'reader', name: 'Reader' },
      ],
      '/api/conversations/first': conversation,
      '/api/conversations/first/tasks': {
        ...emptyTaskPage,
        contextUsage,
        items: [{ id: 'running', requestId: 'req', status: 'RUNNING', executionState: 'RUNNING' }],
      },
    }
    return route.fulfill({
      json: envelope(responses[new URL(route.request().url()).pathname] ?? emptyPage),
    })
  })
  await page.goto('/#/conversations/first')
  const ring = page.getByRole('button', { name: /查看上下文用量/ })
  const details = page.getByRole('region', { name: '上下文用量' })
  const model = page.locator('#task-model')
  await expect(model).toBeVisible()
  await expect(ring).toHaveCount(0)
  await page.locator('#task-message').fill('草稿')
  await expect(ring).toHaveCount(0)
  const sendUsage = (snapshot: typeof call) =>
    page.evaluate(
      (value) => window.dispatchEvent(new CustomEvent('test-usage', { detail: value })),
      snapshot
    )
  await expect(page.locator('.composer-send')).toBeEnabled()
  await sendUsage(call)
  await expect(ring).toBeVisible()
  for (const width of [1280, 375]) {
    await page.setViewportSize({ width, height: 740 })
    const bounds = (await ring.boundingBox())!
    expect(bounds.x + bounds.width).toBeLessThanOrEqual((await model.boundingBox())!.x)
  }
  await ring.focus()
  await page.keyboard.press('Tab')
  await expect(model).toBeFocused()
  await ring.press('Enter')
  await expect(details).toContainText('2,500 / 10,000')
  await expect(details).toContainText('工具调用与结果')
  for (const n of [100, 200]) {
    await sendUsage({ ...call, updatedMicros: n, outputTokens: n })
    await expect(details).toContainText(
      '已用 约 ' + (2500 + n).toLocaleString('zh-CN') + ' / 10,000'
    )
    await expect(ring).toHaveAccessibleName('查看上下文用量，已用 ' + (25 + n / 100) + '%')
  }
  await sendUsage({ ...call, updatedMicros: 201, outputEstimated: false, outputTokens: 190 })
  await expect(details).toContainText('已用 2,690 / 10,000')
  await ring.press('Escape')
  await expect(details).toBeHidden()
  await expect(ring).toBeFocused()
  await page.locator('#task-message').fill('一条尚未发送的新消息')
  await page.locator('#task-model').selectOption('reader')
  await expect(ring).toHaveAccessibleName('查看上下文用量，已用 27%')
  contextUsage = {
    ...call,
    callId: 'call-2',
    sentMicros: 300,
    updatedMicros: 300,
    inputTokens: null,
    breakdown: { ...call.breakdown, tools: 2200 },
  }
  await expect(ring).toHaveAccessibleName('查看上下文用量，已用 30%')
  await sendUsage({ ...call, updatedMicros: 500 })
  await expect(ring).toHaveAccessibleName('查看上下文用量，已用 30%')
  await page.reload()
  await ring.click()
  await expect(details).not.toContainText(/最近一次调用|writer|本次已生成/)
  await expect(details).toContainText('约 3,000 / 10,000')
  await expect(details).toBeInViewport({ ratio: 1 })
  await page.mouse.click(2, 2)
  await expect(details).toBeHidden()
})
