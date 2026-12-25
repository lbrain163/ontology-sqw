// npm run build, then node tests/workbench.mjs with Playwright installed. No external APIs.
import { chromium } from 'playwright'
import assert from 'node:assert/strict'
import path from 'node:path'

const root = path.resolve(process.env.DEMO_DIST || 'dist')
const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
const page = await browser.newPage({ serviceWorkers: 'block', viewport: { width: 1366, height: 768 } })
const errors = []
const button = name => page.getByRole('button', { name, exact: true })
const sse = (event, data) => 'event: ' + event + '\ndata: ' + JSON.stringify(data) + '\n\n'
const defs = [{
  id: 9, name: '自定义流程', code: 'wf_9', status: '草稿',
  graph: { nodes: [{ type: 'start', id: 'a', label: '开始' }, { type: 'end', id: 'b', label: '结束' }], edges: [] },
}]
const agent = { id: 41, name: '备电问数智能体', status: '运行中', workflowVersion: 'V1.0' }
let firstGraph
const inputs = []
const publications = []
page.setDefaultTimeout(6000)
page.on('pageerror', error => errors.push(error.message))
page.on('console', msg => { if (msg.type() === 'error') errors.push(msg.text()) })
await page.addInitScript(() => {
  localStorage.setItem('ontology_token', 'offline')
  localStorage.setItem('ontology_user', JSON.stringify({ roleCode: 'demo_operator' }))
})
await page.route('**/*', async route => {
  const request = route.request()
  const url = new URL(request.url())
  const api = url.pathname
  if (url.origin !== 'http://localhost') return route.abort()
  if (api.startsWith('/assets/')) return route.fulfill({ path: path.join(root, api) })
  if (api === '/workbench') return route.fulfill({ path: path.join(root, 'index.html') })
  if (!api.startsWith('/api/')) return route.fulfill({ status: 204 })
  const reply = data => route.fulfill({ json: { code: 0, data } })
  if (api === '/api/health') return reply({ status: 'UP' })
  if (api === '/api/qa/stats') return reply({ managedQa: true, managedModel: 'DeepSeek-Flash' })
  if (api === '/api/workflow/defs') {
    if (request.method() === 'GET') return reply(defs)
    const body = request.postDataJSON()
    if (!body.id) {
      firstGraph = body.graph
      defs.push({ ...body, code: 'wf_10', id: 10, versions: [], agents: [] })
    } else Object.assign(defs.find(d => d.id === body.id), body)
    return reply(defs.at(-1))
  }
  if (api === '/api/workflow/defs/10/publish') {
    const payload = request.postDataJSON()
    publications.push(payload)
    const d = defs[1]
    const version = 'V1.' + d.versions.length
    d.versions.unshift({ version, graph: payload.graph })
    d.latestVersion = version
    if (payload.agentAction !== 'none') d.agents = [{ ...agent, workflowVersion: version }]
    return reply({ version, agentId: agent.id, agentName: agent.name })
  }
  if (api.startsWith('/api/workflow/defs/')) return reply(defs.find(d => d.id === Number(api.split('/').pop())))
  if (api === '/api/workflow/run') {
    inputs.push(request.postDataJSON())
    const output = {
      mode: 'related', status: 'ok', count: 1, evidence: ['南京江宁备电点 → BP-01'],
      nodes: [{ code: 'BP-01' }],
    }
    return route.fulfill({ contentType: 'text/event-stream', body:
      sse('start', {}) + sse('tool', { name: 'node_end', node_type: 'ontology', node_id: 'ontology_1', output }) +
      sse('delta', { content: '正在查询' }) + sse('end', { status: 'completed', output: { content: '备电设备 BP-01' } }),
    })
  }
  if (request.method() === 'GET') return reply([])
  errors.push(api)
  return route.abort()
})

async function shot(label) {
  if (process.env.WB_SHOTS) await page.screenshot({ path: path.join(process.env.WB_SHOTS, label + '.png'), fullPage: true })
}
try {
  await page.goto('http://localhost/workbench?defId=9')
  await page.locator('.wb-warning').getByText('结束', { exact:true }).waitFor()
  await button('＋ 新建工作流').click()
  await button('创建').click()
  await page.locator('.choices').waitFor()
  assert.deepEqual(firstGraph.nodes.map(n => n.type), ['start', 'ontology', 'llm', 'end'])
  assert.equal(firstGraph.edges.length, 3)
  assert.equal(firstGraph.nodes[1].config.mode, 'related')
  assert.deepEqual(firstGraph.nodes[1].config.objectTypes, ['Project', 'Site', 'Device', 'BackupPower'])
  await shot('simple')
  await button('试问').click()
  for (const text of ['南京江宁备电点有哪些设备？', '其中哪些是备电设备？']) {
    await page.getByLabel('试问内容').fill(text)
    await button('发送试问').click()
    await button('发送试问').waitFor()
  }
  await page.locator('.turn .msg-bubble').nth(1).getByText('备电设备 BP-01').waitFor()
  assert.equal(inputs[1].inputs.history.length, 2)
  assert.deepEqual(inputs[1].inputs.history[1].ontologyCodes, ['BP-01'])
  await page.locator('.turn details summary').first().click()
  await page.getByText('南京江宁备电点 → BP-01').first().waitFor()
  await shot('trial')
  await page.keyboard.press('Escape')
  await page.getByRole('checkbox', {name:'设备',exact:true}).uncheck()
  await page.getByText('未保存', {exact:true}).waitFor()
  await button('专业编排').click()
  await page.locator('.wf-node-head').getByText('生成回答', {exact:true}).click()
  const prompt = page.locator('.wb-side textarea').first()
  await prompt.fill('只依据站点和设备数据回答。')
  await shot('pro')
  await button('简易模式').click()
  await button('专业编排').click()
  assert.equal(await prompt.inputValue(), '只依据站点和设备数据回答。')
  await button('简易模式').click()
  await page.locator('.wb-entry').filter({hasText:'自定义流程'}).click()
  await button('取消').click()
  await button('保存草稿').click()
  await page.getByText('草稿已保存').waitFor()
  const stored = defs[1].graph
  assert.equal(stored.nodes[2].config.systemPrompt,'只依据站点和设备数据回答。')
  assert.deepEqual(stored.nodes[1].config.objectTypes,['Project','Site','BackupPower'])
  assert.deepEqual(stored.edges,firstGraph.edges)
  assert.deepEqual(stored.nodes.map(n=>n.position),firstGraph.nodes.map(n=>n.position))
  await page.reload()
  await page.locator('.choices').waitFor()
  assert.equal(await page.getByRole('checkbox',{name:'设备',exact:true}).isChecked(), false)
  for (const action of ['create','none','update']) {
    await button('发布').click()
    if (action === 'none') await page.getByRole('button',{name:/仅发布工作流/}).click()
    await button('确认发布').click()
    await button('确认发布').waitFor({state:'hidden'})
    await button('发布').waitFor()
    assert.equal(publications.at(-1)?.agentAction, action)
    if (action === 'create') assert.equal(publications.at(-1).agentName, agent.name)
    if (action === 'update') assert.equal(publications.at(-1).agentId,agent.id)
  }
  await page.getByText('V1.2 已发布',{exact:true}).waitFor()
  await button('专业编排').click()
  await page.locator('.palette-item').filter({hasText:'条件分支'}).click()
  await button('简易模式').click()
  await button('进入专业编排').click()
  assert.equal(await page.locator('.wf-node').count(),5)
  await button('简易模式').click()
  await page.getByLabel('搜索工作流').fill('自定义')
  assert.equal(await page.locator('.wb-entry').count(),1)
  await page.locator('.wb-entry').click()
  await button('放弃修改').click()
  await page.locator('.wb-warning').getByText('结束',{exact:true}).waitFor()
  assert.deepEqual(errors,[])
  console.log('PASS workflow template, trial, evidence, graph preservation, publish, mode switching and unsaved changes')
} finally {
  await shot('last')
  await browser.close()
}
