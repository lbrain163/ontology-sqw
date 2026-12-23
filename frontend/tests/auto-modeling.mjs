// DEMO_DIST=/path/to/vite-build node tests/auto-modeling.mjs
// No server needed. Playwright intercepts every request, including all static assets.
import { chromium } from 'playwright'
import assert from 'node:assert/strict'
import path from 'node:path'
import { access } from 'node:fs/promises'
const root = path.resolve(process.env.DEMO_DIST || 'dist')
await access(path.join(root, 'index.html'))
const origin = 'http://localhost'
const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL || 'chrome' })
const page = await browser.newPage({ viewport:{ width:1366, height:840 }, serviceWorkers:'block' })
page.setDefaultTimeout(4500)
const errors = []
page.on('pageerror', e => errors.push(e.message))
const btn = name => page.getByRole('button', { name })
const text = value => page.getByText(value, { exact:true })
const field = name => page.getByLabel(name, { exact:true })
const click = name => btn(name).click()
const check = name => page.getByRole('checkbox', { name, exact:true })
const see = value => page.getByText(value).filter({visible:true}).first().waitFor()
const goto = path => page.goto(origin + path)
async function shot(name) {
  if (process.env.AO_SCREENSHOTS) await page.screenshot({ animations:'disabled', path:path.join(process.env.AO_SCREENSHOTS, name+'.png') })
}
function table(name, label, count, first) {
  return { tableId:name, name, label, columns:Array.from({length:count}, (_,i) =>
    ({name:i ? 'field_' + i : first, data_type:'varchar', description:''})) }
}
const energy = [table('bca_device_basic','设备主表',19,'rated_capacity'), table('bca_station','站点主表',35,'station_code'), table('bca_project_basic','项目主表',8,'project_id')]
const pv = [table('device_ledger','光伏设备',9,'设备编码'), table('site_ledger','光伏站点',5,'点位编码')]
const sources = [
  { sourceId:1, name:'能源管家', database:'bca_energy_basics', bindingId:'energy', revision:'e1', enabled:true, available:true, canReview:true, tableCount:3, fieldCount:62 },
  { sourceId:2, name:'光伏示例', database:'pv_m1', bindingId:'pv', revision:'p1', enabled:true, available:true, canReview:true, canImport:true, tableCount:2, fieldCount:14 },
]
const objects = [
  { code:'Device', cn:'设备', parent:'物理对象', attrs:[{key:'deviceCode', name:'设备编码', type:'String'}] },
  { code:'Site', cn:'点位', parent:'物理对象', attrs:[] },
  { code:'Solar', cn:'光伏站点', parent:'设备', attrs:[] },
]
const relations = [{subject:'Site',object:'Device',name:'挂载于',relationKey:'mounted',rev:'被挂载于'}]
function match(i) {
  const {code, cn:name, parent, attrs}= objects[i]
  return {code, name, parent, reasons:['关键字段一致'], differences:['请核对父类'], attributes:attrs.map(a => ({attrKey:a.key, name:a.name, baseType:a.type}))}
}
const candidates = {
  objects:[
    {candidateId:'a',table:energy[0].name,name:'设备',code:'Device',matches:[match(0)]},
    {candidateId:'b',table:energy[1].name,name:'站点',code:'Station',matches:[match(1),match(2)]},
  ],
  attributes:[
    {candidateId:'c',ownerId:'a',table:energy[0].name,column:'device_code',attrKey:'deviceCode',name:'设备编码',baseType:'String'},
    {candidateId:'d',ownerId:'a',table:energy[0].name,column:'rated_capacity',attrKey:'ratedCapacity',name:'额定容量',baseType:'Decimal'},
    {candidateId:'f',ownerId:'a',table:energy[0].name,column:'station_code',attrKey:'siteCode',name:'站点编码',baseType:'String'},
  ],
  relations:[{candidateId:'e',subjectId:'a',objectId:'b',name:'所属站点',relationKey:'belongsTo',cardinality:'N:1',table:energy[0].name,column:'station_code',targetTable:energy[1].name,targetColumn:'station_code'}],
}
let state = 'running', on = true, stale = false, pending = false, scope, saved, starts = 0, autoCalls = 0, uploads = 0, suggestions = 0, applies = 0
let versions = [{id:1, version:'V1.0', status:'已发布'}]
await page.addInitScript(() => {
  localStorage.setItem('ontology_token','offline')
  localStorage.setItem('ontology_user',JSON.stringify({roleCode:localStorage.getItem('testRole') || 'system'}))
})
await page.route('**/*', async route => {
  const req = route.request()
  const {pathname:url} = new URL(req.url())
  if (!url.startsWith('/api/')) {
    if (url.startsWith('/assets/')) return route.fulfill({path:path.join(root,url)})
    if (req.resourceType() === 'document') return route.fulfill({path:path.join(root,'index.html')})
    return route.fulfill({status:204})
  }
  const reply = data => route.fulfill({json:{code:0,data}})
  const fail = (message,code=42909) => route.fulfill({status:409,json:{code,message}})
  const body = req.headers()['content-type']?.startsWith('application/json') ? req.postDataJSON() : {}
  const api = url.replace('/api/ontology','')
  if (api.startsWith('/auto/')) autoCalls++
  if (api === '/overview') return reply({autoModelEnabled:on, objectTypes:3, relations:1, rules:0, semanticAssets:0})
  if (api === '/objects') return reply(objects)
  if (api === '/relations') return reply(relations)
  if (api === '/versions') return reply(versions)
  if (api === '/ai/suggest') { suggestions++; return reply({summary:'建议创建换电站',objects:[],relations:[],rules:[]}) }
  if (api === '/ai/apply') { applies++; return reply({}) }
  if (api === '/auto/sources') return reply(sources)
  if (api === '/auto/sources/1/settings') {
    sources[0].enabled=body.enabled
    sources[0].revision+='x'
    return reply(sources[0])
  }
  if (api === '/auto/sources/1/tables') return reply({revision:sources[0].revision,tables:energy})
  if (api === '/auto/sources/2/tables') return reply({revision:'p1',tables:pv})
  if (api === '/auto/sources/2/existing') return reply({source:'光伏示例',completed:'2026-12-23',report:'模拟台账报告\n\n术语与字段来源\n\n设备  device_ledger\n  编码 ← device_code\n\n站点  site_ledger\n  站点名称 ← station_name\n\n候选关联（方向和基数待核对）\ndevice_ledger.site → site_ledger.site（挂靠站点）',message:'光伏结果仅供核对'})
  if (api === '/auto/sources/2/reviews') { uploads++; return reply({reviewId:'file1',state:'running'}) }
  if (api === '/auto/reviews/file1') return reply({reviewId:'file1',state:'ready',report:'<script>alert(1)</script>',message:'文件核对完成'})
  if (api === '/auto/scopes') {
    if (Object.keys(body).sort().join() !== 'revision,sourceId,tableIds') errors.push('unexpected scope keys')
    const tables = energy.filter(t=>body.tableIds.includes(t.tableId))
    scope = {...body, sourceName:'能源管家', database:sources[0].database, scopeId:'scope1', tables,
      expiresAt:new Date(Date.now()+600000).toISOString(), models:{chat:'DeepSeek-Flash',embed:'BAAI/bge-m3'},
      fieldCount:tables.reduce((n,t)=>n+t.columns.length,0)}
    return reply(scope)
  }
  if (api === '/auto/jobs') {
    if (stale) return fail('授权已更新')
    if (Object.keys(body).sort().join() !== 'requestId,scopeId') errors.push('unexpected job keys')
    starts++
    return reply({jobId:'job1',state:'queued'})
  }
  if (api === '/auto/jobs/job1' || api === '/auto/jobs/job1/rematch') {
    return reply({jobId:'job1', state, scope, baseRevision:'r1', candidates,
      stage:state==='failed' ? '模型服务超时' : '正在核对表间关联', warnings:state==='partial'?['部分字段待核对']:[]})
  }
  if (api === '/auto/jobs/job1/drafts') {
    saved=body
    versions.unshift({id:2,version:body.version,autoModel:true,status:'草稿'})
    return reply({versionId:2,changes:body.decisions})
  }
  if (api === '/auto/versions/2/changes') return reply({versionId:2,state:'草稿',changes:saved.decisions,sourceName:'能源管家',tables:scope.tableIds, jobId:'job1'})
  if (api === '/versions/2/publish') {
    if (!pending) {
      pending = true
      Object.assign(versions[0],{canRecover:true,recoveryAction:'publish'})
      return fail('图谱同步失败',42031)
    }
    Object.assign(versions[0],{canRecover:false,recoveryAction:'', status:'已发布'})
    return reply({})
  }
  if (api === '/api/health') return reply({status:'UP'})
  if (/^\/(rules|dtypes|enums|terms|api\/datasource\/(datasources|mappings|sync-tasks))$/.test(api)) return reply([])
  errors.push(req.method()+' '+url)
  return fail('接口不在允许列表')
})
try {
  await goto('/ontology?tab=pv-m1')
  await check('光伏设备').waitFor()
  assert.equal(await text('光伏自动建模').count(),0)
  assert.equal(await check('光伏设备').isChecked(),false)
  assert.ok(await btn('确认建模范围').isDisabled())
  await click('查看整库已有结果')
  await see('光伏结果仅供核对')
  await field('检索报告').fill('device_code')
  await see('编码')
  await field('检索报告').fill('')
  await click('候选关联')
  await see('挂靠站点')
  await click('返回选表')
  await click('复核 YAML 文件')
  const upload = (name,content) => page.locator('input[type=file]').setInputFiles({name,mimeType:'application/yaml',buffer:Buffer.from(content)})
  for (const [name,data] of [['bad.csv','x'],['empty.yml',''],['large.yaml',Buffer.alloc(2097153)]]) {
    await upload(name,data)
    await see('请选择非空')
  }
  assert.equal(uploads,0)
  await upload('good.yaml','tables: []')
  await see('文件核对完成')
  await text('查看核对依据和报告原文').click()
  await see('<script>alert(1)</script>')
  assert.equal(uploads,1)
  await click('返回选表')
  await check('光伏设备').check()
  await click('能源管家')
  await check('设备主表').waitFor()
  assert.ok(await btn('确认建模范围').isDisabled())
  await click('按业务描述建模')
  const description = page.locator('textarea')
  await description.fill('换电站业务')
  await click('生成建模建议')
  await see('建议创建换电站')
  await click('从数据源建模')
  await click('按业务描述建模')
  assert.equal(await description.inputValue(),'换电站业务')
  await click('应用全部建议')
  await click(/^(确定|OK)$/)
  await btn('应用全部建议').waitFor({state:'hidden'})
  assert.equal(applies,1)
  assert.equal(suggestions,1)
  await see('新增对象类型')
  await text('AI 辅助建模').click()
  await click('从数据源建模')
  await field('搜索表或字段').fill('rated_capacity')
  await check('设备主表').check()
  await see('单表仅生成')
  await click('确认建模范围')
  await see('1 张表 · 19 个字段')
  await click('返回选表')
  await field('搜索表或字段').fill('项目')
  await check('项目主表').check()
  await click('确认建模范围')
  await see('2 张表 · 27 个字段')
  await click('返回选表')
  await check('项目主表').uncheck()
  await field('搜索表或字段').fill('站点')
  await check('站点主表').check()
  await field('搜索表或字段').fill('')
  await click('只看已选')
  assert.equal(await check('项目主表').count(),0)
  await shot('picker')
  await click('确认建模范围')
  await see('2 张表 · 54 个字段')
  await see('DeepSeek-Flash')
  await see('BAAI/bge-m3')
  await shot('confirm')
  assert.equal(starts,0)
  stale=true
  await click('开始建模')
  await see('本次范围已变化')
  stale=false
  await click('重新检查')
  await check('设备主表').waitFor()
  assert.equal(await check('设备主表').isChecked(),false)
  await check('设备主表').check()
  await check('站点主表').check()
  await click('确认建模范围')
  await click('开始建模')
  await see('正在核对表间关联')
  assert.equal(starts,1)
  state='failed'
  await page.reload()
  await see('模型服务超时')
  await click('重新确认范围并重试')
  await check('设备主表').waitFor()
  assert.equal(await check('设备主表').isChecked(),true)
  state='partial'
  await click('确认建模范围')
  await click('开始建模')
  await see('部分字段待核对')
  assert.equal(starts,2)
  await shot('review')
  assert.ok(await btn('核对草稿改动').isDisabled())
  await click('所属站点')
  await see('请先确认两端对象')
  await click('核对「设备」')
  await click('确认复用「设备」')
  assert.ok(await check('加入 设备编码').isDisabled())
  await check('加入 额定容量').check()
  await shot('attrs')
  await btn(/^站点 站点主表/).click()
  await click('确认复用「点位」')
  await click('所属站点')
  await see('反向关系已存在')
  await field('关系名称').fill('当前所属站点')
  await field('区别说明').fill('当前挂靠与历史挂靠分离')
  await check('已确认含义不同，作为新关系加入草稿').check()
  await btn(/^站点 站点主表/).click()
  await click('暂不采用')
  await click('改名新建')
  await field('新对象名称').fill('电站台账')
  await field('新对象标识').fill('StationRegister')
  await click('核对草稿改动')
  await see('本次共 2 项改动')
  await see('电站台账')
  await click('继续审核')
  await click('暂不采用')
  await btn(/^设备 设备主表/).click()
  await field('匹配对象').selectOption('Site')
  await field('匹配对象').selectOption('Device')
  await click('确认复用「设备」')
  assert.equal(await check('加入 额定容量').isChecked(),false)
  await check('加入 额定容量').check()
  await click('核对草稿改动')
  await see('本次共 1 项改动')
  await field('新草稿版本').fill('V1.0')
  assert.ok(await btn(/^加入草稿$/).isDisabled())
  await field('新草稿版本').fill('V1.6')
  await click(/^加入草稿$/)
  await see('已加入草稿')
  assert.deepEqual(saved.decisions,{objects:[{candidateId:'a',action:'reuse',targetCode:'Device'}],
    attributes:[{candidateId:'d',ownerId:'a',attrKey:'ratedCapacity',name:'额定容量',baseType:'Decimal'}],relations:[]})
  await click('查看版本管理')
  await click('查看改动')
  await see('设备 · 额定容量')
  await click(/^关闭$/)
  const draft = page.locator('tr').filter({hasText:'V1.6'})
  assert.equal(await draft.getByText('回滚').count(),0)
  await draft.getByText('发布',{exact:true}).click()
  await click(/^(确定|OK)$/)
  await see('图谱同步失败')
  await click('重试发布')
  await click(/^(确定|OK)$/)
  await draft.getByText('已发布',{exact:true}).waitFor()
  await text('AI 辅助建模').click()
  await page.locator('.saved').getByText('已发布',{exact:true}).waitFor()
  assert.equal(await page.locator('.saved').getByText('尚未发布').count(),0)
  await goto('/ontology?tab=ai&mode=source&sourceId=1')
  await check('设备主表').check()
  await text('管理数据源').click()
  await text('返回 AI 辅助建模').click()
  await check('设备主表').waitFor()
  assert.equal(await check('设备主表').isChecked(),true)
  await text('管理数据源').click()
  const row = page.locator('.model-settings tr').filter({hasText:'能源管家'})
  await row.getByText('停用建模').click()
  await click(/^(确定|OK)$/)
  await row.getByText('启用建模',{exact:true}).click()
  await row.getByText('去选表').click()
  await check('设备主表').waitFor()
  assert.ok(await btn('确认建模范围').isDisabled())
  await page.setViewportSize({width:390,height:840})
  await shot('mobile')
  assert.ok(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth))
  sources[1].available=false
  sources[1].reason='光伏连接暂不可用'
  await goto('/ontology?tab=pv-m1')
  await see('光伏连接暂不可用')
  assert.equal(await check('设备主表').count(),0)
  assert.equal(await btn('确认建模范围').count(),0)
  sources[0].enabled=false
  await goto('/ontology?tab=ai&mode=source')
  await see('暂无可用来源')
  assert.equal(starts,2)
  const before = autoCalls
  versions = [
    {id:1, version:'V1',status:'已归档',canRollback:true},
    {id:2, version:'V2',status:'已发布',canRollback:false},
    {id:3, version:'V3',status:'草稿',autoModel:true,canRecover:true,recoveryAction:'publish'},
    {id:4, version:'V4',status:'草稿',autoModel:true},
  ]
  on=false
  await goto('/ontology?tab=versions')
  await see('重试发布')
  assert.equal(await btn(/^发布$/).count(),0)
  assert.equal(await btn(/^回滚$/).count(),1)
  assert.equal(await btn('重试发布').count(),1)
  on=true
  await page.evaluate(()=> localStorage.setItem('testRole','readonly'))
  await goto('/ontology?tab=pv-m1')
  await text('AI 辅助建模').click()
  await see('AI 辅助本体建模')
  assert.equal(await btn('从数据源建模').count(),0)
  await page.evaluate(()=> localStorage.setItem('testRole','system'))
  on=false
  await goto('/ontology?tab=ai')
  await see('光伏自动建模')
  assert.equal(await btn('从数据源建模').count(),0)
  assert.equal(autoCalls,before)
  assert.deepEqual(errors,[])
  console.log('Passed: legacy links, roles, original AI, source settings, YAML & history, scopes, retries, partial review, selective draft and publish recovery')
} catch (e) {
  await shot('failed')
  console.error(await page.locator('body').innerText(),errors)
  throw e
} finally {
  await browser.close()
}
