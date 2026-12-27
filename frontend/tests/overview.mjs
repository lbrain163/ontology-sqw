// Build the frontend first, then run node tests/overview.mjs with Playwright and Chrome.
import assert from 'node:assert/strict'
import path from 'node:path'
import { chromium } from 'playwright'

const dist = path.resolve(process.env.DEMO_DIST || 'dist')
const origin = 'http://localhost'
const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
const page = await browser.newPage({ serviceWorkers: 'block' })
page.setDefaultTimeout(5000)
const errors = []
page.on('pageerror', e => errors.push(e.message))
let status = 'UP'
const agent = {
  category: '运维', status: '运行中', systemPrompt: '健康诊断', desc: '根据设备状态进行预测',
  name: '设备 AI 健康诊断', callCount: 2849,
}
const overview = {
  kpi: { instances: 422, objectTypes: 18, attributes: 76, rules: 5, dataSources: 7, pendingCandidates: 3 },
  businessGraph: {
    objects: { Project: 2, Customer: 2, Site: 4, Device: 401, Alarm: 5, WorkOrder: 3 },
    links: { serve: 2, organize: 3, mount: 70, generate_alarm: 5, drive_workorder: 3 },
  },
  energyMix: [{ name: '光伏', value: 401 }, { name: '储能', value: 0 }],
}
await page.addInitScript(() => {
  localStorage.setItem('ontology_token', 'offline')
  localStorage.setItem('ontology_user', JSON.stringify({ roleCode: sessionStorage.getItem('role') || 'system', id: 1 }))
  localStorage.setItem('ontology_hidden_menus', JSON.stringify({ 1: ['/agents', '/overview'] }))
})
await page.route('**/*', route => {
  const { origin: site, pathname: url } = new URL(route.request().url())
  if (site !== origin) return route.abort()
  if (url.startsWith('/assets/')) return route.fulfill({ path: path.join(dist, url) })
  if (route.request().isNavigationRequest()) return route.fulfill({ path: path.join(dist, 'index.html') })
  if (!url.startsWith('/api/')) return route.fulfill({ status: 204 })
  const ok = data => route.fulfill({ json: { code: 0, data } })
  if (url === '/api/overview') return ok(overview)
  if (url === '/api/health') return ok({ status: 'UP', components: [{ name: 'mysql', status: 'UP', latencyMs: 4 }] })
  if (url === '/api/overview/auto-ontology') {
    if (status === 'ERROR') return route.fulfill({ status: 503 })
    return ok({ name: 'auto-ontology', label: 'NVIDIA Auto Ontology', status, detail: '测试探测', latencyMs: 0 })
  }
  if (url === '/api/agent/biz') return ok([
    { ...agent, id: 1 }, { ...agent, id: 2, name: agent.name.repeat(5), callCount: 123456789012 },
    { ...agent, id: 3, agentKind: 'workflow', workflowDefId: 1, workflowVersion: 'V1.0' },
  ])
  if (url === '/api/qa/stats') return ok({ managedQa: true })
  return ok([])
})

try {
  await page.goto(origin + '/overview')
  const ao = page.locator('.service').filter({ hasText: 'NVIDIA Auto Ontology' })
  await ao.getByText('正常', { exact: true }).waitFor()
  assert.equal(await page.locator('aside').getByText('本体应用').count(), 0)
  assert.equal(await page.locator('aside').getByText('业务智能体').count(), 1)
  assert.equal(await page.locator('.quick a[href="/ontology"]').innerText(), '本体模型')
  for (const [url, title] of [['/ontology', '本体模型'], ['/data-modeling', '数据建模']]) {
    const item = page.locator('aside a[href="' + url + '"]')
    assert.equal(await item.innerText(), title)
    await item.click()
    await page.waitForURL(origin + url)
    await page.locator('.page-title').filter({ hasText: title }).waitFor()
    assert.equal(await page.locator('.page-title').innerText(), title)
    assert.equal(await page.locator('.crumb b').innerText(), title)
    assert((await page.title()).startsWith(title + ' · '))
  }
  await page.locator('aside a[href="/overview"]').click()
  await ao.getByText('正常', { exact: true }).waitFor()
  assert.equal(await page.locator('.entity').last().innerText(), '设备\n401')
  await page.getByText('已覆盖 1 类 · 401 台设备').waitFor()
  await page.getByRole('button', { name: '设备运维' }).click()
  await page.locator('.entity').last().getByText('工单').waitFor()
  assert.equal(await page.locator('.entity').last().getAttribute('href'), '/graph?concept=WorkOrder')
  assert.equal(await page.locator('.quick a[href="/data-modeling?tab=ai"]').count(), 1)
  for (const [code, label] of Object.entries({ DOWN: '异常', DISABLED: '未启用', UNCONFIGURED: '未配置', RESTRICTED: '待探测', ERROR: '未知' })) {
    status = code
    await page.getByRole('button', { name: '刷新数据' }).click()
    await ao.getByText(label, { exact: true }).waitFor()
    assert.equal(await page.locator('.service[data-status="UP"]').count(), 1)
    assert.equal(await page.locator('.entity').count(), 4)
  }
  await page.goto(origin + '/system')
  await page.locator('.tab').filter({ hasText: '用户管理' }).waitFor()
  assert.equal(await page.getByText('菜单管理').count(), 0)
  await page.goto(origin + '/agents')
  await page.locator('.agent-calls').first().waitFor()
  for (const width of [1180, 1300, 1478, 1920]) {
    await page.setViewportSize({ width, height: 900 })
    const valid = await page.locator('.agent-card').evaluateAll(cards => cards.every(card => {
      const lines = [...card.querySelectorAll('.agent-calls > div')]
      return card.scrollWidth <= card.clientWidth && lines.length === 2 && lines.every(line => {
        const text = document.createRange()
        text.selectNodeContents(line)
        return text.getClientRects().length === 1 && line.scrollWidth <= line.clientWidth
      })
    }))
    assert(valid, 'agent label or number wrapped at ' + width)
  }
  await page.evaluate(() => sessionStorage.setItem('role', 'readonly'))
  await page.goto(origin + '/data-modeling')
  await page.waitForURL(origin + '/overview')
  await page.locator('.quick').waitFor()
  assert.equal(await page.locator('.quick a[href^="/data-modeling"], .quick a[href="/qa"]').count(), 0)
  assert.equal(await page.locator('aside').getByText('系统管理').count(), 0)
  assert.deepEqual(errors, [])
  console.log('Overview health, scenes, navigation, roles and agent layouts passed')
} finally {
  await browser.close()
}
