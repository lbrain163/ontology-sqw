// Run after npm run build with Playwright available: node tests/qa.mjs
// All requests are intercepted, including the built frontend assets.
import { chromium } from 'playwright'
import assert from 'node:assert/strict'
import path from 'node:path'
import { access } from 'node:fs/promises'

const root = path.resolve(process.env.DEMO_DIST || 'dist')
await access(path.join(root, 'index.html'))
const origin = 'http://localhost'
const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
const page = await browser.newPage({ serviceWorkers: 'block' })
page.setDefaultTimeout(4500)
const errors = []
page.on('pageerror', e => errors.push(e.message))
const button = name => page.getByRole('button', { name, exact: true })
const last = page.locator('.qa-messages .msg').last()
const sse = (event, data) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`
const question = '山东今年光伏发电量日期排名情况'
const history = [
  { id: 71, role: 'user', content: '上月发电量是多少？\n请给出单位。' },
  { id: 72, role: 'assistant', content: '**上月发电量**\n1,200 kWh', reasoning: '检索记录',
    citations: [{ docName: '历史资料', snippet: '仅作为引用' }], model: '演示模型' },
]
let response
let managedQa = true
let canApproveManaged = false

await page.addInitScript(() => {
  localStorage.setItem('ontology_token', 'offline')
  localStorage.setItem('ontology_user', JSON.stringify({ roleCode: 'system' }))
  // Exercise both copy paths without writing to the system clipboard.
  window.copies = []
  window.copyMode = 'native'
  Object.defineProperty(navigator, 'clipboard', { value: {
    async writeText(text) {
      if (window.copyMode !== 'native') throw new DOMException('Denied', 'NotAllowedError')
      window.copies.push(text)
    },
  } })
  const exec = document.execCommand.bind(document)
  document.execCommand = (command, ...args) => {
    if (command !== 'copy') return exec(command, ...args)
    if (window.copyMode !== 'fallback') return false
    const el = document.activeElement
    window.copies.push(el instanceof HTMLTextAreaElement
      ? el.value.slice(el.selectionStart, el.selectionEnd) : String(window.getSelection()))
    return true
  }
})
await page.route('**/*', async route => {
  const req = route.request()
  const url = new URL(req.url())
  if (url.origin !== origin) {
    errors.push('Unexpected origin: ' + url.origin)
    return route.abort()
  }
  const api = url.pathname
  if (api.startsWith('/assets/')) return route.fulfill({ path: path.join(root, api) })
  if (api === '/qa' || api === '/kb') return route.fulfill({ path: path.join(root, 'index.html') })
  if (!api.startsWith('/api/')) return route.fulfill({ status: 204 })
  const reply = data => route.fulfill({ json: { code: 0, data } })
  if (api === '/api/health') return reply({ status: 'UP' })
  if (api === '/api/qa/stats') return reply({ managedQa })
  if (api === '/api/qa/sessions' && req.method() === 'GET') return reply([{ id: 12, title: '发电量历史会话' }])
  if (api === '/api/qa/sessions/12/messages') return reply(history)
  if (api === '/api/kb/stats') return reply({ managedQa, canApproveManaged, vectorChunks: 5 })
  if (api === '/api/kb/spaces') return reply([{ id: 1, name: '测试空间', cfg: {} }])
  if (api === '/api/kb/spaces/1/docs') {
    if (req.method() === 'POST') return reply({ status: '已索引', chunks: 1 })
    return reply([{ id: 7, name: '旧记录', hasOriginal: false, chunks: 0, status: '已索引' }])
  }
  if (api === '/api/qa/ask' && req.method() === 'POST') {
    if (response === null) return // Leave the request pending until the user stops it.
    return route.fulfill({ contentType: 'text/event-stream', body: response })
  }
  errors.push(req.method() + ' ' + api)
  return route.abort()
})

async function ask(sessionId, body, ...expected) {
  response = body
  await page.locator('.qa-chat textarea').fill(question)
  const request = page.waitForRequest('**/api/qa/ask')
  await button('发送').click()
  const sent = (await request).postDataJSON()
  assert.equal(sent.question, question)
  assert.equal(sent.sessionId, sessionId)
  if (body === null) {
    assert.equal(await last.locator('button[aria-label="复制回答"]:enabled').count(), 0)
    const previous = page.locator('.qa-messages .msg').filter({ hasText: '新会话回答' })
    await previous.getByRole('button', { name: '复制回答' }).click()
    assert.equal(await page.evaluate(() => window.copies.pop()), '新会话回答')
    await button('停止生成').click()
  }
  await button('发送').waitFor()
  const message = await last.innerText()
  for (const text of expected) assert.ok(message.includes(text), `Expected "${text}" in "${message}"`)
  if (!body?.includes('event: end')) assert.equal(await last.locator('.fb-btn').count(), 0)
}

try {
  await page.goto(origin + '/qa')
  await page.getByText(/仅可提交公开示例.*硅基流动.*MiniMax/).waitFor()
  assert.deepEqual((await page.locator('.quick-chip').allTextContents()).map(s => s.split(' ')[0]),
    ['ESS-02', 'PV-0088', 'P0088', '设备台账有哪些必填信息？'])
  await ask(undefined, sse('error', { code: 60006, sessionId: 45, message: '演示环境未开放模型调用' }),
    '错误码 60006', '演示环境未开放模型调用')
  await ask(45, sse('end', { sessionId: 45, messageId: 7, content: '首次重试成功' }), '首次重试成功', '有用')
  await ask(45, sse('delta', { content: '已有内容' }) + sse('error', { code: 60003, message: '模型返回错误' }),
    '已有内容', '错误码 60003', '模型返回错误')
  await ask(45, '', '连接中断', '请重试')
  const citations = Array.from({ length: 10 }, (_, i) => ({
    docName: '示例资料' + i, score: 0.78, snippet: '相关内容'.repeat(80),
  }))
  await ask(45, sse('end', { sessionId: 45, messageId: 8, content: '**资料不足**，<i>没有排名</i>', citations }),
    '资料不足', '<i>没有排名</i>', '参考来源（10）', '相似度 0.7800')
  assert.equal(await last.locator('.msg-bubble strong').innerText(), '资料不足')
  assert.equal(await last.locator('.msg-bubble i').count(), 0)
  assert.equal(await last.locator('details[open]').count(), 0)
  const messages = await page.locator('.qa-messages').boundingBox()
  const answer = await last.locator('.msg-bubble').boundingBox()
  assert.ok(answer.y >= messages.y && answer.y + answer.height <= messages.y + messages.height)
  await last.locator('summary').first().click()
  assert.ok(await last.locator('.citation-text').first().isVisible())
  await last.getByRole('button', { name: '复制回答' }).click()
  assert.deepEqual(await page.evaluate(() => window.copies), ['**资料不足**，<i>没有排名</i>'])
  await page.getByText('已复制', { exact: true }).waitFor()
  await ask(45, sse('start', { model: 'DeepSeek-Flash' }) + sse('end', { sessionId: 45, messageId: 9, model: '', content: '无资料' }), '无资料')
  assert.doesNotMatch(await last.innerText(), /DeepSeek-Flash/)

  managedQa = false
  await page.reload()
  await page.getByText('储能电站电池簇告警如何处置？').waitFor()
  assert.equal(await page.locator('.managed-notice').count(), 0)
  await ask(undefined, sse('start', { sessionId: 70 }) + sse('delta', { content: '部分内容' }),
    '部分内容', '连接中断', '请重试')
  await ask(70, sse('start', { sessionId: 70 }) + sse('end', { sessionId: 70, messageId: 9, content: '重发成功' }),
    '重发成功', '有用')

  await page.reload()
  await ask(undefined, sse('end', { sessionId: 57, messageId: 11, content: '新会话回答' }), '新会话回答', '有用')
  await ask(57, null, '已停止生成')
  assert.equal(await last.getByRole('button', { name: '复制回答' }).count(), 0)
  assert.doesNotMatch(await last.innerText(), /连接中断|请求失败/)
  await page.locator('.qa-sessions .session-title').click()
  await last.getByText('上月发电量', { exact: true }).waitFor()
  await button('复制问题').click()
  const draft = page.locator('.qa-chat textarea')
  await draft.fill('尚未提交的输入')
  await page.evaluate(() => { window.copyMode = 'fallback' })
  await button('复制回答').click()
  assert.deepEqual(await page.evaluate(() => window.copies), history.map(m => m.content))
  assert.equal(await draft.inputValue(), '尚未提交的输入')
  assert.equal(await draft.evaluate(el => document.activeElement === el), true)
  await page.evaluate(() => { window.copyMode = 'denied' })
  await button('复制问题').click()
  await page.getByText(/复制失败.*手动复制/).waitFor()
  assert.deepEqual(await page.evaluate(() => window.copies), history.map(m => m.content))
  managedQa = true
  await page.goto(origin + '/kb')
  await page.getByText('未上传原件', { exact: true }).waitFor()
  assert.ok(await button('重索引').isDisabled())
  await page.getByText('已向量化 5 片').waitFor()
  await button('召回测试').click()
  await page.getByText(/请勿输入敏感信息.*硅基流动/).waitFor()
  await page.locator('.modal-close').click()
  await button('＋ 上传知识文件').click()
  const approval = page.locator('.modal-box input[type=checkbox]')
  assert.equal(await approval.count(), 0)

  canApproveManaged = true
  await page.reload()
  await button('＋ 上传知识文件').click()
  const file = page.locator('.modal-box input[type=file]')
  await file.setInputFiles({ name: 'a.txt', mimeType: 'text/plain', buffer: Buffer.from('A') })
  assert.equal(await approval.isChecked(), false)
  await approval.check()
  await file.setInputFiles({ name: 'b.txt', mimeType: 'text/plain', buffer: Buffer.from('B') })
  assert.equal(await approval.isChecked(), false)
  await approval.check()
  const upload = page.waitForRequest(req => req.method() === 'POST' && req.url().endsWith('/api/kb/spaces/1/docs'))
  await button('上传').click()
  assert.match((await upload).postData(), /name="managedApproved"\s+true/)
  assert.deepEqual(errors, [])
  console.log('PASS QA session reuse, history copy, clipboard fallback and failure, SSE errors, early EOF, success, cancellation and managed knowledge approvals')
} finally {
  await browser.close()
}
