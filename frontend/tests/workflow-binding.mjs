// npm run build && node tests/workflow-binding.mjs (requires Playwright and Chrome)
import { chromium } from 'playwright'
import assert from 'node:assert/strict'
import path from 'node:path'

const dist = path.resolve(process.env.DEMO_DIST || 'dist')
const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
const page = await browser.newPage({ serviceWorkers: 'block', viewport: { width: 1440, height: 900 } })
page.setDefaultTimeout(6000)
const button = name => page.getByRole('button', { name, exact: true })
const workflow = { defId: 55, versionId: 7, name: '备电问数工作流', version: 'V1.0' }
const errors = []
page.on('pageerror', error => errors.push(error.message))
let agents = []
let saved
const evidence = { id: 'node_lookup', toolType: 'workflow', server: 'ontology', status: 'completed',
  displayName: '本体查询', result: { mode: 'related', count: 1, evidence: ['PR012 → P0021 → BP-01'] } }

await page.addInitScript(() => {
  localStorage.setItem('ontology_token', 'offline')
  localStorage.setItem('ontology_user', JSON.stringify({ roleCode: 'demo_operator' }))
})
await page.route('**/*', route => {
  const req = route.request()
  const url = new URL(req.url())
  if (url.origin !== 'http://localhost') return route.abort()
  const api = url.pathname
  if (api.startsWith('/assets/')) return route.fulfill({ path: path.join(dist, api) })
  if (api === '/agents') return route.fulfill({ path: path.join(dist, 'index.html') })
  const reply = data => route.fulfill({ json: { code: 0, data } })
  if (api === '/api/health') return reply({ status: 'UP' })
  if (api === '/api/qa/stats') return reply({ managedQa: true, managedModel: 'DeepSeek-Flash' })
  if (api === '/api/agent/biz' && req.method() === 'GET') return reply(agents)
  if (api === '/api/workflow/published') return reply([workflow])
  if (api === '/api/agent/biz' || api === '/api/agent/biz/3') {
    saved = req.postDataJSON()
    const agent = { ...agents[0], ...saved, id: 3 }
    agent.agentKind = agent.workflowDefId ? 'workflow' : 'config'
    agent.workflowName = agent.workflowDefId ? workflow.name : ''
    agent.workflowVersion = agent.workflowDefId ? workflow.version : ''
    agents = [agent]
    return reply(agent)
  }
  if (api === '/api/agent/biz/3/chat') {
    const answer = { content: '南京江宁备电点', toolCalls: [evidence] }
    return route.fulfill({ contentType: 'text/event-stream', body: 'event: end\ndata: ' + JSON.stringify(answer) + '\n\n' })
  }
  if (req.method() === 'GET') return reply([])
  errors.push(api)
  return route.abort()
})

try {
  await page.goto('http://localhost/agents')
  await button('＋ 新建智能体').click()
  await page.getByPlaceholder('如 设备健康诊断助手').fill('备电问数智能体')
  await page.locator('#workflow-version').fill('备电')
  await page.getByRole('option', { name: /备电问数工作流/ }).click()
  await button('保存').click()
  const link = page.locator('.agent-card .workflow-link')
  await link.waitFor()
  assert.equal(saved.workflowDefId, workflow.defId)
  assert.equal(saved.workflowVersionId, workflow.versionId)
  assert.equal(await link.getAttribute('href'), '/workbench?defId=55')
  await button('编辑').click()
  await page.locator('.workflow-field .el-select').getByText(/备电问数工作流.*V1.0/).waitFor()
  await button('保存').click()
  await page.locator('.modal-box').waitFor({ state: 'hidden' })
  assert.ok(!('workflowDefId' in saved))
  await page.goto('http://localhost/agents?agentId=3')
  await page.getByText('智慧能源一期有哪些站点？', { exact: true }).click()
  await page.getByText(/查询依据 · 1 条记录/).click()
  await page.getByText('PR012 → P0021 → BP-01').waitFor()
  await page.locator('.drawer-mask .modal-close').click()
  await button('编辑').click()
  await button('解除引用').click()
  await button('保存').click()
  await link.waitFor({ state: 'hidden' })
  assert.equal(saved.workflowDefId, null)
  assert.equal(saved.workflowVersionId, null)
  assert.deepEqual(errors, [])
  console.log('PASS workflow picker, binding round-trip, deep links, ontology evidence and unbinding')
} finally {
  await browser.close()
}
