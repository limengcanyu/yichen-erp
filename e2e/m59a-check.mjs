import { chromium } from 'playwright-core'

// M59-A 回归：工单成本表（docs/production-cost-accounting-design.md §5）
// 关键断言：侧栏「工单成本」入口存在（坑 49）；页面渲染真机造数工单；
// 料/工/费分项与工时、实际成本、单位成本口径正确；行展开抽屉给出分批入库；
// 「只看异常」与期间筛选能发出对应参数；无接口/页面异常。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const PERIOD = '2026-12'
const WO = 'WO-M59A-2'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

const reportUrls = []
page.on('response', async r => {
  const u = r.url()
  if (u.includes('/reports/production/')) reportUrls.push(u.split('/api')[1])
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 80)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 侧栏入口（坑 49：菜单是手写数组，不是权限渲染） ----
  const menu = page.locator('.el-menu-item', { hasText: '工单成本' }).first()
  check('侧栏有「工单成本」入口', (await menu.count()) > 0)
  if (await menu.count()) {
    await menu.click()
    await page.waitForURL(u => u.pathname.includes('/report/work-order-cost'), { timeout: 8000 })
  } else {
    await page.goto(BASE + '/report/work-order-cost', { waitUntil: 'networkidle' })
  }
  await page.waitForTimeout(2000)
  check('路由落在 /report/work-order-cost', page.url().includes('/report/work-order-cost'), page.url())
  check('首屏就调了工单成本接口', reportUrls.some(u => u.includes('work-order-cost')), reportUrls[0] || '无')

  // ---- 页面主体 ----
  const title = flat(await page.locator('.el-card').first().innerText())
  check('有「期间」与「只看异常」筛选项', title.includes('期间') && title.includes('只看异常'))

  // 期间筛选（选 2026-12），确保看到造数
  const monthInput = page.locator('.el-date-editor input').first()
  await monthInput.click()
  await monthInput.fill(PERIOD)
  await monthInput.press('Enter')
  await page.waitForTimeout(2000)

  const row = page.locator('.el-table__body tbody tr', { hasText: WO }).first()
  check(`工单表里有 ${WO}`, (await row.count()) > 0)
  const text = flat(await row.innerText())
  check('完工数量 5.00', text.includes('5.00'))
  check('材料成本 8.00', text.includes('8.00'))
  check('人工成本 20.00', text.includes('20.00'))
  check('制造费用 4.00', text.includes('4.00'))
  check('报工工时 180 分', text.includes('180分'))
  check('重估差额 8.00', text.includes('8.00'))
  check('实际成本 40.00', text.includes('40.00'))
  check('单位成本 8.0000', text.includes('8.0000'))

  // 指标卡：合计是「当前筛选结果」的合计，先按关键字把范围收到这一张工单
  await page.fill('input[placeholder="工单号 / 物料编码 / 物料名称"]', WO)
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1800)
  const metrics = flat(await page.locator('.metrics').innerText())
  check('指标卡：工单数 1', metrics.includes('工单数1'), metrics.slice(0, 60))
  check('指标卡：实际成本 ¥40.00', metrics.includes('¥40.00'), metrics.slice(0, 120))
  check('指标卡：异常工单 0', metrics.includes('异常工单0'), metrics.slice(-60))

  // ---- 行展开：分批入库 ----
  await row.locator('td').first().click()
  await page.waitForTimeout(1500)
  const drawer = page.locator('.el-drawer').last()
  await drawer.waitFor({ state: 'visible', timeout: 8000 })
  const dhead = flat(await drawer.locator('.el-drawer__header').innerText())
  check('抽屉标题带工单号与物料编码', dhead.includes(WO) && dhead.includes('MES-MAT'), dhead)
  const dbody = flat(await drawer.innerText())
  check('抽屉给出两批批次号', dbody.includes('M59A2-A') && dbody.includes('M59A2-B'))
  check('抽屉合计数量 5.00', dbody.includes('5.00'))
  check('抽屉提示「按入库流水粒度」', dbody.includes('按入库流水粒度'))

  await page.screenshot({ path: 'e2e/m59a-batches.png', fullPage: true })
  await page.locator('.el-drawer__close-btn').last().click()
  await page.waitForTimeout(900)
  await page.screenshot({ path: 'e2e/m59a-work-order-cost.png', fullPage: true })

  // ---- 只看异常 ----
  const before = reportUrls.length
  await page.locator('.el-checkbox', { hasText: '只看异常' }).click()
  await page.waitForTimeout(1500)
  check('勾「只看异常」会重新请求并带 onlyAbnormal=true',
    reportUrls.slice(before).some(u => u.includes('onlyAbnormal=true')))
  check('异常筛选后工单表为空（造数工单不是异常）',
    (await page.locator('.el-table__body tbody tr', { hasText: WO }).count()) === 0)
  await page.locator('.el-checkbox', { hasText: '只看异常' }).click()
  await page.waitForTimeout(1200)

  // ---- 关键字搜索 ----
  await page.fill('input[placeholder="工单号 / 物料编码 / 物料名称"]', WO)
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1500)
  check('关键字能命中工单', (await page.locator('.el-table__body tbody tr', { hasText: WO }).count()) > 0)
  check('关键字进了接口参数', reportUrls.slice(-3).some(u => u.includes('keyword=')))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 ' + e.message)
}

check('无页面异常 / 无未预期接口错误', errors.length === 0, errors.slice(0, 3).join(' | '))
await browser.close()
console.log(`\nM59-A 回归：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
