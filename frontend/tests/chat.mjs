// Run after npm run build with Playwright available: node tests/chat.mjs
// The built application, APIs and streams are all served locally via route interception.
import { chromium } from 'playwright'
import assert from 'node:assert/strict'
import path from 'node:path'

const root = path.resolve(process.env.DEMO_DIST || 'dist')
const origin = 'http://localhost'
const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
const page = await browser.newPage({ serviceWorkers: 'block', viewport: { width: 1650, height: 1100 } })
page.setDefaultTimeout(4500)
const errors = []
page.on('pageerror', e => errors.push(e.message))
const button = name => page.getByRole('button', { name, exact: true })
const sse = (event, data) => `event: ${event}\r\ndata: ${JSON.stringify(data)}\r\n\r\n`
const demo = { id: 2, name: '光伏发电预测', category: '经营', status: '运行中', model: '旧模型' }
const savedQuestion = '11月份有光伏站点发了多少电量？\n按站点列出。'
const savedAnswer = '**发电量**\n站点 A  520 kWh\n站点 B  380 kWh'
const hit = { docId: 13, chunkId: 15, snippet: '光伏告警样例', score: 0.72 }
const tool = { id: 'kb', name: 'kb_search', displayName: '知识库检索', status: 'completed', result: { hits: [hit] } }
const def = { id: 4, name: '问答流程', graph: { nodes: [{ id: 'llm', type: 'llm', label: '问答节点' }] } }
const model = 'DeepSeek-Flash'
let managedQa = true
let response

await page.addInitScript(() => {
  localStorage.setItem('ontology_token', 'offline')
  localStorage.setItem('ontology_user', JSON.stringify({ roleCode: 'demo_operator' }))
  // Keep copied content inside this page, never in the operator's system clipboard.
  window.copies = []
  Object.defineProperty(navigator, 'clipboard', { value: { writeText: async text => window.copies.push(text) } })
})
await page.route('**/*', async route => {
  const req = route.request()
  const url = new URL(req.url())
  if (url.origin !== origin) {
    errors.push(url.origin)
    return route.abort()
  }
  const api = url.pathname
  if (api.startsWith('/assets/')) return route.fulfill({ path: path.join(root, api) })
  if (['/agents', '/apps', '/workbench'].includes(api)) return route.fulfill({ path: path.join(root, 'index.html') })
  if (!api.startsWith('/api/')) return route.fulfill({ status: 204 })
  const reply = data => route.fulfill({ json: { code: 0, data } })
  const stream = body => route.fulfill({ contentType: 'text/event-stream', body })
  if (api === '/api/health') return reply({ status: 'UP' })
  if (api === '/api/qa/stats') return reply({ managedQa, managedModel: managedQa ? model : '' })
  if (api === '/api/agent/biz') return reply([demo])
  if (api === '/api/apps') return reply([{ ...demo, kind: 'chat', config: { model: '旧模型' } }])
  if (api === '/api/agent/sessions') return reply([{ id: 17, title: '历史会话' }])
  if (api === '/api/agent/sessions/17/messages') {
    return reply({ messages: [
      { id: 8, role: 'user', content: savedQuestion },
      { id: 9, role: 'assistant', content: savedAnswer, reasoning: '历史思考过程', toolCalls: [tool] },
    ] })
  }
  if (api === '/api/agent/biz/2/chat' || api === '/api/apps/2/chat') {
    if (response !== null) return stream(response)
    return
  }
  if (api === '/api/apps/alarm-judge') return reply({ source: 'llm+ontology+rules', verdict: '测试研判', steps: [] })
  if (api === '/api/workflow/defs') return reply([def])
  if (api === '/api/workflow/defs/4') return reply(def)
  if (api === '/api/workflow/preview') return reply({ model, modelSource: 'managed', modelConfigResolved: true })
  if (api === '/api/workflow/run') return stream(sse('start', {}) + sse('delta', { content: '测试回答' }) + sse('end', { status: 'completed' }))
  if (req.method() === 'GET') return reply([])
  errors.push(api)
  return route.abort()
})

async function ask(url, data, expected) {
  response = data
  await page.locator('.chat-main textarea').fill('北京市今年的光伏发电收益')
  const start = page.waitForRequest('**' + url)
  await button('发送').click()
  const payload = (await start).postDataJSON()
  if (data === null) {
    assert.equal(await page.locator('.chat-main .msg').last().locator('button[aria-label="复制回答"]:enabled').count(), 0)
    await button('停止').click()
  }
  await button('发送').waitFor()
  assert.match(await page.locator('.chat-main .msg-bubble').last().innerText(), expected)
  return payload
}

try {
  for (const [view, url] of [['/agents', '/api/agent/biz/2/chat'], ['/apps', '/api/apps/2/chat']]) {
    await page.goto(origin + view)
    await button(view === '/agents' ? '开始对话' : '打开对话').click()
    await page.locator('.chat-main .managed-notice').getByText(/DeepSeek-Flash/).waitFor()
    assert.doesNotMatch(await page.locator('.drawer-mask').innerText(), /未配置 LLM|旧模型|默认模型/)
    const body = sse('start', { sessionId: 27 }) + sse('tool', { id: 'kb', name: 'kb_search', status: 'running' }) +
      sse('tool', tool) + sse('delta', { content: '部分结果' }) +
      sse('end', { content: '**缺少数据**<i>样例</i>', toolCalls: [tool] })
    const sent = await ask(url, body, /缺少数据<i>样例<\/i>/)
    assert.deepEqual(sent, { question: '北京市今年的光伏发电收益' })
    assert.equal(await page.locator('.tool-call-card').count(), 1)
    await page.locator('.tool-call-card summary').click()
    await page.getByText('光伏告警样例').waitFor()
    await button('复制问题').click()
    await button('复制回答').click()
    assert.deepEqual(await page.evaluate(() => window.copies), [sent.question, '**缺少数据**<i>样例</i>'])
    const retry = await ask(url, sse('delta', { content: '已返回' }), /已返回.*连接中断/s)
    assert.equal(retry.sessionId, 27)
    await ask(url, sse('error', { message: '请求已达限额' }), /请求已达限额/)
    await ask(url, null, /已停止生成/)
    await page.locator('.session-title').first().click()
    await page.getByText('站点 B  380 kWh').waitFor()
    const input = page.locator('.chat-main textarea')
    await input.fill('尚未发送的草稿')
    await button('复制问题').click()
    await button('复制回答').click()
    assert.deepEqual(await page.evaluate(() => window.copies.slice(2)), [savedQuestion, savedAnswer])
    assert.equal(await input.inputValue(), '尚未发送的草稿')
    assert.equal((await ask(url, body, /缺少数据/)).sessionId, 17)
    await page.locator('.drawer-mask .modal-close').click()
    if (view === '/apps') {
      await button('开始研判').click()
      await page.getByText('测试研判').waitFor()
    }
  }
  await page.goto(origin + '/workbench')
  await page.locator('.wb-entry').filter({ hasText: def.name }).click()
  await page.locator('.wb-canvas').getByText('问答节点', { exact: true }).click()
  await button('预览最终 Prompt').click()
  await button('模型信息').click()
  await page.getByText('MiniMax（服务端托管）').waitFor()
  await page.locator('.modal-close').click()
  await button('试问').click()
  await page.locator('.trial-drawer').getByRole('button', { name: '高级输入（JSON）' }).click()
  await page.locator('.modal-box .managed-notice').getByText(/DeepSeek-Flash/).waitFor()
  await button('开始运行').click()
  await page.getByText('测试回答', { exact: true }).waitFor()
  managedQa = false
  await page.goto(origin + '/agents?agentId=2')
  await page.locator('.chat-main').waitFor()
  assert.equal(await page.locator('.managed-notice').count(), 0)
  const sent = await ask('/api/agent/biz/2/chat', sse('end', { content: '正常回答' }), /正常回答/)
  assert.deepEqual(sent.history, [])
  assert.deepEqual(errors, [])
  console.log('PASS managed agent, app chat, evidence, history, message copy, errors, cancellation, alarm, workflow and self-hosted chat')
} finally {
  await browser.close()
}
