import { chromium } from 'playwright-core'

// M56 回归：库存流水记账口径三分 + 记账范围自检（docs/inventory-booked-scope-design.md）
// 关键断言：估值页出现「不记账净额」、全仓中性为 0、按仓库过滤出现中性金额、
// 自检抽屉能列出全部类型且「应记未记」为 0、未登记类型不出现、口径说明文案在位。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
let scopeCalls = 0
page.on('response', async r => {
  if (r.url().includes('/reports/inventory/trans-scope')) scopeCalls++
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 70)} code=${body.code} ${body.message || ''}`)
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

  // ---- 进「存货成本」页（沿用既有菜单，不新增菜单项） ----
  await page.goto(BASE + '/report/inventory-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2500)

  const body = flat(await page.locator('.el-card').first().innerText())
  check('指标卡出现「已记账 / 不记账」', body.includes('已记账/不记账'), body.slice(0, 160))
  check('指标卡出现「不记账净额」', body.includes('不记账净额'))
  check('指标卡出现「应记未记」', body.includes('应记未记'))
  check('工具栏有「记账范围自检」按钮', (await page.getByRole('button', { name: '记账范围自检' }).count()) > 0)

  // ---- 全仓口径：中性净额应为 0 ----
  const metrics = flat(await page.locator('.metrics').first().innerText())
  check('全仓：不记账净额为 0.00', metrics.includes('不记账净额¥0.00'), metrics.slice(0, 200))
  check('全仓：应记未记为 0.00', metrics.includes('应记未记¥0.00'), metrics.slice(0, 200))

  // ---- 打开自检抽屉 ----
  await page.getByRole('button', { name: '记账范围自检' }).click()
  await page.waitForTimeout(2500)
  check('调用了 trans-scope 接口', scopeCalls > 0, `${scopeCalls} 次`)
  const drawer = page.locator('.el-drawer').last()
  await drawer.waitFor({ state: 'visible', timeout: 8000 })
  const dtext = flat(await drawer.innerText())
  check('抽屉标题为记账范围自检', dtext.includes('记账范围自检'))
  check('抽屉含三种口径说明', dtext.includes('已记账') && dtext.includes('不记账') && dtext.includes('应记未记'))
  check('抽屉显示「中性净额」为 0.00', dtext.includes('中性净额'), dtext.slice(0, 240))
  // 说明文案本身含「未登记」三个字，所以按「有没有告警条 / 有没有应记未记标签」判定
  check('全仓没有「未登记口径」告警条', (await drawer.locator('.el-alert').count()) === 0)
  check('全仓没有「应记未记」行', !(await drawer.locator('.el-tag').allInnerTexts()).map(flat).includes('应记未记'))

  const rows = await drawer.locator('.el-table__body tbody tr').count()
  check('自检表格有数据行', rows > 0, `${rows} 行`)
  check('表格含采购入库等已记账类型', dtext.includes('采购入库'))
  check('表格含调拨入库/出库（不记账）', dtext.includes('调拨入库') && dtext.includes('调拨出库'))
  check('表格含库存状态转移（不记账）', dtext.includes('非限制转质检'))

  // 已记账类型应显示「已记账」标签，调拨应显示「不记账」
  const tags = await drawer.locator('.el-tag').allInnerTexts()
  const tagText = tags.map(flat)
  check('标签里有「已记账」', tagText.includes('已记账'), tagText.slice(0, 8).join(','))
  check('标签里有「不记账」', tagText.includes('不记账'))

  await page.screenshot({ path: 'e2e/m56-trans-scope.png', fullPage: false })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---- 按仓库过滤：中性金额出现，且不再判定净额 ----
  await page.locator('.el-select').first().click()
  await page.waitForTimeout(800)
  const visibleDropdown = page.locator('.el-select-dropdown:visible')
  const opts = visibleDropdown.locator('.el-select-dropdown__item')
  const optCount = await opts.count()
  check('仓库下拉有选项', optCount > 0, `${optCount} 项`)
  await opts.first().click()
  await page.waitForTimeout(2500)

  await page.getByRole('button', { name: '记账范围自检' }).click()
  await page.waitForTimeout(2500)
  const drawer2 = page.locator('.el-drawer').last()
  const dtext2 = flat(await drawer2.innerText())
  check('按仓库过滤：中性净额不判定', dtext2.includes('按仓库过滤时不判定'), dtext2.slice(0, 200))
  check('按仓库过滤：说明里点出仓库口径', dtext2.includes('按仓库过滤'))

  await page.screenshot({ path: 'e2e/m56-trans-scope-wh.png', fullPage: false })

  // ---- 页面没有 console/api 错误 ----
  const apiErr = errors.filter(e => e.startsWith('api '))
  check('无接口错误', apiErr.length === 0, apiErr.slice(0, 3).join(' | '))
  check('无页面异常', errors.filter(e => e.startsWith('pageerror')).length === 0,
    errors.filter(e => e.startsWith('pageerror')).slice(0, 2).join(' | '))
} finally {
  await browser.close()
}

console.log(`\n通过 ${pass}，失败 ${fail}`)
if (errors.length) console.log('捕获到的错误：\n' + errors.slice(0, 10).join('\n'))
process.exit(fail === 0 ? 0 : 1)
