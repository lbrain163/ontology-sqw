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
// 保存过的旧版备电流程仍需原样打开和编辑，不能套用新建工作流的图。
const legacyNodes = [
  { id: 'start_1', type: 'start', label: '开始' },
  { id: 'ontology_1', type: 'ontology', label: '本体查询', config: {
    mode: 'related', objectTypes: ['Project', 'Site', 'Device', 'BackupPower'], keyword: '{{question}}', limit: 20,
  } },
  { id: 'llm_1', type: 'llm', label: '生成回答', config: {
    systemPrompt: '根据备电台账回答。', userPrompt: '{{question}}', contextSources: ['ontology_1'],
  } },
  { id: 'end_1', type: 'end', label: '结束' },
].map((node, i) => ({ ...node, position: { x: 50 + i * 205, y: 150 } }))
const legacyGraph = {
  nodes: legacyNodes,
  edges: legacyNodes.slice(1).map((node, i) => ({ id: 'path_' + i, source: legacyNodes[i].id, target: node.id })),
}
const defs = [{
  id: 9, name: '自定义流程', code: 'wf_9', status: '草稿',
  graph: { nodes: [{ type: 'start', id: 'a', label: '开始' }, { type: 'end', id: 'b', label: '结束' }], edges: [] },
}, {
  id: 10, name: '备电巡检工作流', code: 'wf_10', graph: legacyGraph, versions: [], agents: [],
}]
const agent = { id: 41, name: '备电巡检智能体', status: '运行中', workflowVersion: 'V1.0' }
const inputs = []
const publications = []
page.setDefaultTimeout(6000)
page.on('pageerror', error => errors.push(error.message))
page.on('console', msg => { if (msg.type() === 'error') errors.push(msg.text()) })
await page.addInitScript(() => {
  window.copies = []
  Object.defineProperty(navigator, 'clipboard', { value: { writeText: async text => window.copies.push(text) } })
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
    if (body.id) return reply(Object.assign(defs.find(d => d.id === body.id), body))
    defs.push({ ...body, code: 'wf_11', id: 11, versions: [], agents: [] })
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
  if (process.env.WB_SHOTS) await page.screenshot({ path: path.join(process.env.WB_SHOTS, label + '.png'), fullPage: true, animations: 'disabled' })
}
const canvas = page.locator('.wb-canvas')
const back = button('返回工作流列表')
const node = id => canvas.locator('.vue-flow__node[data-id="' + id + '"]')
async function checkCanvas(graph) {
  await canvas.waitFor()
  assert.doesNotMatch(await page.locator('.workbench').innerText(), /简易模式|专业编排|编排摘要/)
  await page.waitForFunction(expected => {
    const board = document.querySelector('.wb-canvas')
    if (!board) return false
    const bounds = board.getBoundingClientRect()
    const nodes = [...board.querySelectorAll('.vue-flow__node')]
    return nodes.length === expected && nodes.every(node => {
      const r = node.getBoundingClientRect()
      return r.width && r.height && r.left >= bounds.left && r.right <= bounds.right && r.top >= bounds.top && r.bottom <= bounds.bottom
    })
  }, graph.nodes.length)
  for (const n of graph.nodes) await node(n.id).getByText(n.label, { exact: true }).first().waitFor()
  if (graph.edges.length) await canvas.locator('.vue-flow__edge').nth(graph.edges.length - 1).waitFor({ state: 'attached' })
  assert.equal(await canvas.locator('.vue-flow__edge').count(), graph.edges.length)
  const bounds = await canvas.boundingBox()
  const { width, height } = page.viewportSize()
  assert.ok(bounds.width > width / 2 && bounds.height > height / 2 && bounds.y + bounds.height <= height + 1,
    '白板应占据主要工作区并完整显示在首屏 ' + JSON.stringify(bounds))
  assert.equal(await page.getByText('未保存', { exact: true }).count(), 0)
}
try {
  await page.goto('http://localhost/workbench?defId=9')
  await checkCanvas(defs[0].graph)
  await page.locator('.wb-warning').getByText('结束', { exact: true }).waitFor()
  await back.click()
  await page.getByRole('button', { name: /新建工作流$/ }).click()
  const modal = page.locator('.modal-box')
  assert.doesNotMatch(await modal.innerText(), /备电|简易模式|专业编排/)
  assert.equal(await modal.locator('.wb-options').count(), 0)
  const name = modal.getByLabel('工作流名称')
  const desc = modal.getByLabel('说明')
  assert.equal(await name.inputValue(), '')
  assert.equal(await desc.inputValue(), '')
  assert.equal(await button('创建').isDisabled(), true)
  await shot('new')
  await name.fill('光伏出力预测日报')
  await desc.fill('汇总次日光伏出力')
  await button('创建').click()
  await page.waitForURL('**/workbench?defId=11')
  const created = defs[2]
  assert.equal(created.name, '光伏出力预测日报')
  assert.equal(created.desc, '汇总次日光伏出力')
  assert.deepEqual(created.graph.nodes.map(n => n.type), ['start', 'end'])
  assert.deepEqual(created.graph.edges.map(e => [e.source, e.target]), [created.graph.nodes.map(n => n.id)])
  await checkCanvas(created.graph)
  await shot('blank')
  await button('插入节点').click()
  await page.getByRole('menuitem', { name: '本体查询' }).click()
  await canvas.locator('.vue-flow__node').nth(2).waitFor()
  await back.click()
  await button('保存并继续').click()
  await page.locator('.wb-entry').first().waitFor()
  const queryNode = created.graph.nodes.find(n => n.type === 'ontology')
  assert.deepEqual(created.graph.edges.map(e => [e.source, e.target]), [['start_1', queryNode.id], [queryNode.id, 'end_1']])
  await page.locator('.wb-entry').filter({ hasText: created.name }).getByText('3 个节点').click()
  await checkCanvas(created.graph)
  await back.click()
  await page.locator('.wb-entry').filter({ hasText: defs[1].name }).click()
  await checkCanvas(legacyGraph)
  await shot('canvas')
  await button('收起节点库').click()
  await button('全屏编排').click()
  await button('退出全屏').waitFor()
  await button('重置缩放').click()
  await canvas.getByText('100%', { exact: true }).waitFor()
  await button('放大').click()
  await canvas.getByText('100%', { exact: true }).waitFor({ state: 'hidden' })
  await button('缩小').click()
  await button('适应画布').click()
  await checkCanvas(legacyGraph)
  await shot('fullscreen')
  await page.keyboard.press('Escape')
  await button('全屏编排').waitFor()
  await button('展开节点库').click()
  await page.getByRole('button', { name: /^运行记录/ }).click()
  await button('刷新运行记录').waitFor()
  await button('编排白板').click()
  await checkCanvas(legacyGraph)
  await button('试问').click()
  for (const text of ['南京江宁备电点有哪些设备？', '其中哪些是备电设备？']) {
    await page.getByLabel('试问内容').fill(text)
    await button('发送试问').click()
    await button('发送试问').waitFor()
  }
  await page.locator('.turn .msg-bubble').nth(1).getByText('备电设备 BP-01').waitFor()
  assert.deepEqual(inputs[0].definition.edges, legacyGraph.edges)
  assert.equal(inputs[1].inputs.history.length, 2)
  assert.deepEqual(inputs[1].inputs.history[1].ontologyCodes, ['BP-01'])
  await page.locator('.turn details summary').first().click()
  await page.getByText('南京江宁备电点 → BP-01').first().waitFor()
  await shot('trial')
  const firstTurn = page.locator('.turn').first()
  await firstTurn.getByRole('button', { name: '复制问题' }).click()
  await firstTurn.getByRole('button', { name: '复制回答' }).click()
  assert.deepEqual(await page.evaluate(() => window.copies), ['南京江宁备电点有哪些设备？', '备电设备 BP-01'])
  await page.keyboard.press('Escape')
  await node('ontology_1').click()
  const device = page.locator('input[type="checkbox"][value="Device"]')
  await device.uncheck()
  await page.getByText('未保存', { exact: true }).waitFor()
  await button('关闭配置').click()
  await node('llm_1').click()
  const prompt = page.getByPlaceholder('系统角色设定')
  assert.equal(await prompt.inputValue(), legacyNodes[2].config.systemPrompt)
  await prompt.fill('只依据站点和设备数据回答。')
  await shot('config')
  await back.click()
  await button('取消').click()
  assert.equal(await prompt.inputValue(), '只依据站点和设备数据回答。')
  await button('保存草稿').click()
  await page.getByText('草稿已保存').waitFor()
  const stored = defs[1].graph
  assert.equal(stored.nodes[2].config.systemPrompt, '只依据站点和设备数据回答。')
  assert.deepEqual(stored.nodes[2].config.contextSources, ['ontology_1'])
  assert.equal(stored.nodes[1].config.mode, 'related')
  assert.deepEqual(stored.nodes[1].config.objectTypes, ['Project', 'Site', 'BackupPower'])
  assert.deepEqual(stored.edges, legacyGraph.edges)
  assert.deepEqual(stored.nodes.map(n => n.position), legacyNodes.map(n => n.position))
  await page.reload()
  await checkCanvas(stored)
  await node('ontology_1').click()
  assert.equal(await device.isChecked(), false)
  await button('关闭配置').click()
  for (const action of ['create', 'none', 'update']) {
    await button('发布').click()
    if (action === 'create') {
      assert.match(await modal.locator('.chosen').innerText(), /仅发布工作流/)
      await page.getByRole('button', { name: /发布为智能体/ }).click()
    }
    if (action === 'none') await page.getByRole('button', { name: /仅发布工作流/ }).click()
    await button('确认发布').click()
    await button('确认发布').waitFor({ state: 'hidden' })
    await button('发布').waitFor()
    assert.equal(publications.at(-1)?.agentAction, action)
    if (action === 'create') assert.equal(publications.at(-1).agentName, agent.name)
    if (action === 'update') assert.equal(publications.at(-1).agentId, agent.id)
  }
  await page.getByText('V1.2 已发布', { exact: true }).waitFor()
  await page.getByLabel('搜索节点').fill('条件')
  assert.equal(await page.locator('.palette-item').count(), 1)
  await button('条件分支').click()
  await canvas.locator('.vue-flow__node').nth(4).waitFor()
  await back.click()
  await button('放弃修改').click()
  await page.getByLabel('搜索工作流').fill('自定义')
  assert.equal(await page.locator('.wb-entry').count(), 1)
  await page.locator('.wb-entry').click()
  await page.locator('.wb-warning').getByText('结束', { exact: true }).waitFor()
  await node('a').locator('.vue-flow__handle-right').dragTo(node('b').locator('.vue-flow__handle-left'))
  await canvas.locator('.vue-flow__edge').waitFor({ state: 'attached' })
  await page.locator('.wb-warning').waitFor({ state: 'hidden' })
  await back.click()
  await button('保存并继续').click()
  await page.locator('.wb-entry').first().waitFor()
  assert.deepEqual(defs[0].graph.edges.map(e => [e.source, e.target]), [['a', 'b']])

  // 只影响画布选区。输入框、弹窗和试问抽屉中的按键不能误删图元素。
  await page.goto('http://localhost/workbench?defId=10')
  await checkCanvas(stored)
  await node('llm_1').click()
  await prompt.press('Home')
  await prompt.press('Delete')
  assert.equal(await prompt.inputValue(), '依据站点和设备数据回答。')
  await button('编辑工作流名称和说明').click()
  await page.keyboard.press('Delete')
  await button('取消').click()
  await button('试问').click()
  await page.getByLabel('试问内容').press('Backspace')
  await page.keyboard.press('Escape')
  await page.locator('.trial-drawer').waitFor({ state: 'hidden' })
  assert.equal(await canvas.locator('.wf-node').count(), 4)

  await button('关闭配置').click()
  // 水平 SVG 路径的高度为零，待面板收起并重新适配后点击路径中点。
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))))
  const line = await canvas.locator('.vue-flow__edge-interaction').first().boundingBox()
  await page.mouse.click(line.x + line.width / 2, line.y + line.height / 2)
  await button('删除连线').waitFor()
  await page.keyboard.press('Delete')
  await button('删除连线').waitFor({ state: 'hidden' })
  assert.equal(await canvas.locator('.vue-flow__edge').count(), 2)
  assert.equal(await canvas.locator('.wf-node').count(), 4)
  await node('llm_1').click()
  await page.keyboard.press('Delete')
  await node('llm_1').waitFor({ state: 'detached' })
  assert.equal(await canvas.locator('.vue-flow__edge').count(), 0)
  assert.equal(await canvas.locator('.wb-side').count(), 0)
  await node('ontology_1').click()
  await page.keyboard.press('Backspace')
  await node('ontology_1').waitFor({ state: 'detached' })
  await page.keyboard.press('Delete')
  assert.equal(await canvas.locator('.wf-node').count(), 2)
  await back.click()
  await button('放弃修改').click()
  await page.locator('.wb-entry').filter({ hasText: defs[1].name }).click()
  await checkCanvas(stored)

  // 拖动选中的节点不一定会打开配置栏，按键仍应作用于白板上高亮的节点。
  const box = await node('llm_1').boundingBox()
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2)
  await page.mouse.down()
  await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2 + 75, { steps: 8 })
  await page.mouse.up()
  await node('llm_1').locator('.wf-node.selected').waitFor()
  await page.keyboard.press('Delete')
  await node('llm_1').waitFor({ state: 'detached' })
  assert.equal(await canvas.locator('.vue-flow__edge').count(), 1)
  await page.getByText('未保存', { exact: true }).waitFor()
  assert.deepEqual(errors, [])
  console.log('PASS Delete/Backspace, input safety, trial message copy, blank workflow, canvas controls, legacy graph, trial, evidence, draft, publish and unsaved changes')
} finally {
  await shot('last')
  await browser.close()
}
