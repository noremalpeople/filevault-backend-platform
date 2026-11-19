import assert from 'node:assert/strict'
import { chromium } from 'playwright-core'
import { randomBytes } from 'node:crypto'
import { mkdir } from 'node:fs/promises'
import { join } from 'node:path'
import { syntheticPdf } from './synthetic-pdf.mjs'

const base = new URL(process.env.FILEVAULT_BROWSER_URL ?? 'http://127.0.0.1:8091')
assert.equal(base.hostname, '127.0.0.1')
assert.equal(base.protocol, 'http:')
const browser = await chromium.launch({ channel: 'chrome', headless: true, chromiumSandbox: true })
try {
  const page = await (await browser.newContext({ viewport: { width: 1440, height: 1080 } })).newPage()
  page.setDefaultTimeout(35_000)
  const screenshotRoot = process.env.FILEVAULT_AI_SCREENSHOTS
  async function save(name) {
    if (!screenshotRoot) return
    await mkdir(screenshotRoot, { recursive: true })
    await page.screenshot({ path: join(screenshotRoot, name + '.png'), fullPage: true })
  }
  await page.goto(base.href)
  await page.getByRole('button', { name: '创建账号' }).click()
  await page.getByLabel('用户名').fill('a5_' + randomBytes(5).toString('hex'))
  await page.getByLabel('密码').fill(randomBytes(16).toString('hex'))
  await page.getByRole('button', { name: '注册', exact: true }).click()
  await page.getByText('账号已创建，可以登录。').waitFor()
  await page.getByRole('button', { name: '登录', exact: true }).click()
  await page.getByRole('heading', { name: '我的文件' }).waitFor()
  const bilingual = [
    { file: { name: 'finch-gallery.txt', mimeType: 'text/plain', buffer: Buffer.from(
      'The Finch display case temperature sensor calibration interval is 16 hours.') },
      question: 'Finch 展柜温度传感器多久校准一次？', citation: 'sensor calibration interval is 16 hours' },
    { file: { name: 'linden-orchard.txt', mimeType: 'text/plain', buffer: Buffer.from(
      'Linden 光照传感器的检查间隔为十一小时。') },
      question: 'How often is the Linden light sensor checked?', citation: '光照传感器的检查间隔为十一小时' },
  ]
  const files = [
    { name: 'quartz-network.pdf', mimeType: 'application/pdf',
      buffer: syntheticPdf('Quartz gateway listens on TCP port 7319. TLS protects transport.') },
    { name: 'cobalt-network.md', mimeType: 'text/markdown',
      buffer: Buffer.from('# Cobalt gateway\nCobalt gateway listens on TCP port 8294. TLS protects transport.') },
    ...bilingual.map(item => item.file),
  ]
  for (const file of files) {
    await page.locator('input[type=file]').setInputFiles(file)
    await page.getByRole('button', { name: '开始上传' }).click()
    await page.getByRole('row').filter({ hasText: file.name }).waitFor()
  }
  await save('01-files')
  await page.getByRole('link', { name: 'AI 知识库' }).click()
  await page.getByText('本地检索模式', { exact: false }).waitFor()
  for (const file of files) {
    const row = page.getByRole('listitem').filter({ hasText: file.name })
    await row.getByRole('button', { name: '创建索引' }).click()
    await row.getByText('可检索', { exact: true }).waitFor()
  }
  const firstRow = page.getByRole('listitem').filter({ hasText: files[0].name })
  const rebuild = page.waitForResponse(response =>
    response.url().endsWith('/index?rebuild=true') && response.request().method() === 'POST')
  await firstRow.getByRole('button', { name: '重建索引' }).click()
  assert.equal((await rebuild).status(), 202)
  await firstRow.getByText('可检索', { exact: true }).waitFor()
  await save('02-indexed')
  await page.getByRole('checkbox', { name: files[0].name }).check()
  await page.getByLabel('问题或关注点').fill('Quartz gateway TCP port')
  await page.getByRole('button', { name: '查找原文' }).click()
  await page.getByRole('region', { name: '原文搜索结果' }).getByText('第 1 页', { exact: false }).waitFor()
  await page.getByLabel('问题或关注点').fill('Which TCP port does the Quartz gateway listen on?')
  await page.getByRole('button', { name: '执行任务' }).click()
  await page.getByText('Quartz gateway listens on TCP port 7319.', { exact: false }).waitFor()
  assert.ok(await page.getByText('第 1 页', { exact: false }).count())
  const sourceDownload = page.waitForEvent('download')
  await page.getByRole('link', { name: files[0].name, exact: true }).click()
  assert.equal((await sourceDownload).suggestedFilename(), files[0].name)
  await page.getByText('执行步骤', { exact: true }).click()
  await page.getByText('search_documents', { exact: false }).waitFor()
  await save('03-question')
  const streamRoute = '**/api/v1/ai/stream/chat'
  await page.route(streamRoute, async route => {
    const upstream = await route.fetch()
    const events = (await upstream.text()).split('\n\n').filter(Boolean)
    assert.ok(events.some(event => event.includes('event: evidence_check')))
    assert.ok(events.some(event => event.includes('event: complete')))
    // Deliver a genuine prefix only. The UI must recover via GET, without submitting another turn.
    await route.fulfill({ status: 200, contentType: 'text/event-stream', body: events.slice(0, 4).join('\n\n') + '\n\n' })
  }, { times: 1 })
  const replay = page.waitForRequest(request => request.method() === 'GET' && /\/ai\/stream\/.*\?after=[1-9]/.test(request.url()))
  await page.getByLabel('问题或关注点').fill('And what port is it?')
  await page.getByRole('button', { name: '执行任务' }).click()
  await replay
  await page.getByText('And what port is it?', { exact: true }).waitFor()
  await page.reload()
  await page.getByText('And what port is it?', { exact: true }).waitFor()
  assert.equal(await page.locator('.ai-turn').count(), 2)
  const stored = Promise.withResolvers()
  const release = Promise.withResolvers()
  await page.route(streamRoute, async route => {
    try {
      const response = await route.fetch()
      assert.ok((await response.text()).includes('event: complete'))
      stored.resolve()
    } catch (error) { stored.reject(error) }
    await release.promise
    await route.abort().catch(() => {})
  }, { times: 1 })
  await page.getByLabel('问题或关注点').fill('Which TCP port does Quartz gateway listen on?')
  await page.getByRole('button', { name: '执行任务' }).click()
  await stored.promise
  const afterRefresh = page.waitForRequest(request => request.method() === 'GET' && /\/ai\/stream\/.*\?after=0/.test(request.url()))
  try {
    await page.reload({ waitUntil: 'domcontentloaded' })
    await afterRefresh
  } finally { release.resolve() }
  await page.getByText('Which TCP port does Quartz gateway listen on?', { exact: true }).waitFor()
  assert.equal(await page.locator('.ai-turn').count(), 3)
  await page.getByLabel('问题或关注点').fill('What is the Quartz database archive retention budget policy?')
  await page.getByRole('button', { name: '执行任务' }).click()
  const refusal = page.locator('.ai-turn').last()
  await refusal.getByText('授权文档证据不足', { exact: true }).waitFor()
  assert.equal(await refusal.getByText('来源引用').count(), 0)
  await page.getByRole('button', { name: '新会话', exact: true }).click()
  await page.getByRole('checkbox', { name: files[0].name }).check()
  await page.getByLabel('任务', { exact: true }).selectOption('summarize')
  await page.getByRole('button', { name: '执行任务' }).click()
  await page.getByText('以下是授权文档的有界摘录，供摘要参考。', { exact: true }).waitFor()
  assert.ok(await page.locator('.ai-sources').getByText('7319', { exact: false }).count())
  await page.getByRole('button', { name: '新会话', exact: true }).click()
  await page.getByRole('checkbox', { name: files[0].name }).check()
  await page.getByRole('checkbox', { name: files[1].name }).check()
  await page.getByLabel('任务', { exact: true }).selectOption('compare')
  await page.getByRole('button', { name: '执行任务' }).click()
  await page.locator('.ai-sources').getByText('8294', { exact: false }).waitFor()
  assert.ok(await page.locator('.ai-sources').getByText('7319', { exact: false }).count())
  await save('04-compare')
  await page.getByRole('link', { name: '返回文件' }).click()
  await page.getByRole('row').filter({ hasText: files[0].name }).getByRole('button', { name: '删除', exact: true }).click()
  await page.getByRole('button', { name: '确认删除', exact: true }).click()
  await page.getByRole('row').filter({ hasText: files[0].name }).waitFor({ state: 'detached' })
  await page.getByRole('link', { name: 'AI 知识库' }).click()
  await page.getByRole('alert').filter({ hasText: '已删除，或当前账号无权访问' }).waitFor()
  assert.equal(await page.locator('.ai-turn').count(), 0)
  for (const item of bilingual) {
    await page.getByRole('button', { name: '新会话', exact: true }).click()
    for (const file of files.slice(1)) {
      await page.getByRole('checkbox', { name: file.name }).setChecked(file.name === item.file.name)
    }
    await page.getByLabel('任务', { exact: true }).selectOption('chat')
    await page.getByLabel('问题或关注点').fill(item.question)
    await page.getByRole('button', { name: '执行任务' }).click()
    const turn = page.locator('.ai-turn').last()
    await turn.getByRole('link', { name: item.file.name, exact: true }).waitFor()
    await turn.getByText(item.citation, { exact: false }).waitFor()
    assert.equal(await turn.getByText('授权文档证据不足').count(), 0)
  }
  console.log('PASS A11 real Chrome: upstream SSE prefix, browser replay without repost, citations, refusal, summary, compare, reload, deletion')
  console.log('PASS A21 real Chrome: English-to-Chinese and Chinese-to-English question evidence through the live SSE stack')
} finally { await browser.close() }
