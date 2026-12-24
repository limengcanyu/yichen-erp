import { chromium } from 'playwright-core'

// M59-B 回归：制造费用归集与分配（docs/production-cost-accounting-design.md §3 D4–D18、§7）
// 关键断言：侧栏「制造费用」入口存在（坑 49 三处都要改）；归集单过账后 5101 与归集合计一致；
// 分配后 5101 归零、差额按「账面 − 还挂在 5101 上的金额」算仍是 0（不是 −合计）；
// 分摊明细逐条落在入库流水上、合计恒等于归集单合计；无接口/页面异常。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const PERIOD = '2026-12'
const WO = 'MI20261214-001'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

const apiUrls = []
page.on('response', async r => {
  const u = r.url()
  if (u.includes('/finance/overhead')) apiUrls.push(u.split('/api')[1])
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
  const menu = page.locator('.el-menu-item', { hasText: '制造费用' }).first()
  check('侧栏有「制造费用」入口', (await menu.count()) > 0)
  if (await menu.count()) {
    // 财务管理是二级菜单：父级没展开时子项 ul 高度为 0，元素在但不可见，得先点开父级
    if (!(await menu.isVisible())) {
      await page.locator('.el-sub-menu__title', { hasText: '财务管理' }).first().click()
      await page.waitForTimeout(600)
    }
    await menu.click()
    await page.waitForURL(u => u.pathname.includes('/finance/overhead'), { timeout: 8000 })
  } else {
    await page.goto(BASE + '/finance/overhead', { waitUntil: 'networkidle' })
  }
  await page.waitForTimeout(2500)
  check('路由落在 /finance/overhead', page.url().includes('/finance/overhead'), page.url())
  check('首屏就调了归集单接口', apiUrls.some(u => u.includes('/finance/overhead/period')), apiUrls[0] || '无')
  check('首屏也问了最新分配批次', apiUrls.some(u => u.includes('/finance/overhead/allocation')), apiUrls.slice(-2).join(' , '))

  // ---- 指标卡 ----
  const metrics = flat(await page.locator('.metrics').innerText())
  check('归集合计 ¥8,000.00', metrics.includes('归集合计¥8,000.00'), metrics.slice(0, 80))
  check('5101 账面余额 0.00（分配后已归零）', metrics.includes('5101账面余额¥0.00'), metrics.slice(0, 160))
  check('差额 0.00（不是 −8,000.00）', metrics.includes('差额¥0.00') && !metrics.includes('-8,000.00'), metrics.slice(0, 220))
  check('可分配入库单 58', metrics.includes('可分配入库单58'), metrics.slice(-120))
  check('已排除 2 张 / ¥4.00', metrics.includes('已排除2') && metrics.includes('¥4.00'), metrics.slice(-80))

  // ---- 归集单卡片 ----
  const blocks = page.locator('.el-card.block')
  const collect = flat(await blocks.nth(0).innerText())
  check('归集单状态「已过账」', collect.includes('已过账'))
  check('归集单号 OH202612-001', collect.includes('OH202612-001'), collect.slice(0, 120))
  check('归集凭证 PZ20261224-008', collect.includes('PZ20261224-008'))
  // 明细是 el-input / el-input-number —— 值在 input.value 里，不在 innerText（坑：别拿表格文本断言输入框）
  const itemVals = (await blocks.nth(0).locator('input')
    .evaluateAll(els => els.map(e => e.value))).join('|')
  check('明细含 6602 车间水电 5,800', itemVals.includes('6602') && itemVals.includes('5800'), itemVals.slice(0, 80))
  check('明细含 6601 车间管理人员工资 2,200',
    itemVals.includes('6601') && itemVals.includes('2200') && itemVals.includes('车间管理人员工资'), itemVals.slice(0, 120))
  check('归集合计 ¥8,000.00', collect.includes('合计¥8,000.00'), collect.slice(-160))
  check('过账后不能改：没有「保存草稿 / 过账」按钮',
    (await page.getByRole('button', { name: '保存草稿' }).count()) === 0
      && (await page.getByRole('button', { name: /^过账/ }).count()) === 0)

  // ---- 分配卡片 ----
  const allocCard = flat(await blocks.nth(1).innerText())
  check('分配状态「已分配」', allocCard.includes('已分配'))
  check('分配单号 OA202612-001', allocCard.includes('OA202612-001'), allocCard.slice(0, 120))
  check('分配凭证 PZ20261224-067', allocCard.includes('PZ20261224-067'))
  check('分摊合计 ¥8,000.00（尾差被最后一条吸收）', allocCard.includes('分摊合计¥8,000.00'), allocCard.slice(-200))
  check('分配金额取归集单合计', allocCard.includes('分配金额取归集单合计¥8,000.00'))
  const baseSel = flat(await blocks.nth(1).locator('.el-select').first().innerText())
  check('分摊标准回填成实际用的「按入库数量」', baseSel.includes('按入库数量'), baseSel)
  check('已分配期间「应用分配」不可再点',
    await page.getByRole('button', { name: '应用分配' }).isDisabled())
  check('已分配期间能「反分配」', (await page.getByRole('button', { name: '反分配' }).count()) > 0)

  // ---- 分摊明细表 ----
  const rows = blocks.nth(1).locator('.el-table__body tbody tr')
  const lineCount = await rows.count()
  check('分摊明细 58 行（一条完工入库流水一行）', lineCount === 58, String(lineCount))
  const firstRow = flat(await rows.first().innerText())
  check(`第一行是 ${WO}`, firstRow.includes(WO), firstRow.slice(0, 80))
  check('明细带调整单号 CA2026…', firstRow.includes('CA2026'))
  check('明细状态「已分摊」', firstRow.includes('已分摊'), firstRow.slice(-40))

  await page.screenshot({ path: 'e2e/m59b-overhead.png', fullPage: true })
  check('截图已生成', true, 'e2e/m59b-overhead.png')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 ' + e.message)
}

check('无页面异常 / 无未预期接口错误', errors.length === 0, errors.slice(0, 3).join(' | '))
await browser.close()
console.log(`\nM59-B 回归：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
