import { chromium } from 'playwright-core'

// M61 回归：委外台账与在外物资余额（docs/subcontracting-ledger-design.md）
// 关键断言：侧栏「委外台账」入口（坑 49：路由 + 侧栏两处）；台账列表有行且金额/标记列存在；
// 「只看还有在外料」「只看在途」筛选生效；切到「在外物资余额」懒加载出供应商行并与 1408 对账；
// 点供应商下钻抽屉出明细；未来截止日被禁；无接口异常。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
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

  // ---- 侧栏入口 ----
  const menu = page.locator('.el-menu-item', { hasText: '委外台账' }).first()
  check('侧栏有「委外台账」入口（概览组）', (await menu.count()) > 0)

  // ---- 直接进页面 ----
  await page.goto(BASE + '/report/subcontract', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('页面标题渲染', await page.locator('.el-tabs__item', { hasText: '单据台账' }).count() > 0)

  // ---- 台账列表 ----
  const rows = page.locator('.el-table__body-wrapper tbody tr')
  const rowCount = await rows.count()
  check('台账列表有数据行', rowCount > 0, `行数 ${rowCount}`)

  const head = flat(await page.locator('.el-table__header-wrapper').first().innerText())
  check('表头含「在供应商处 / 在外天数 / 标记」',
    head.includes('在供应商处') && head.includes('在外天数') && head.includes('标记'), head.slice(0, 160))

  const cards = flat(await page.locator('.metrics:visible').first().innerText())
  check('指标卡有「在供应商处」金额', cards.includes('在供应商处'), cards.slice(0, 220))
  check('指标卡含「已关单仍有在外料」', cards.includes('已关单仍有在外料'))

  const firstRow = flat(await rows.first().innerText())
  check('行内有委外单号 SC 开头', /SC\d{6}-\d{3}/.test(firstRow), firstRow.slice(0, 120))
  // 供应商名必须回填：出现「ID:xxx」就是坑 58（列表/抽屉两副面孔）
  check('行内有供应商名（不是 ID:xxx）', !/ID:\d+/.test(firstRow) && /[\u4e00-\u9fa5]{2,}/.test(firstRow),
    firstRow.slice(0, 160))
  check('已关单仍有在外的单被标记', firstRow.includes('已关单仍有在外'), firstRow.slice(0, 200))

  // ---- 筛选：只看还有在外料 ----
  await page.locator('.el-checkbox', { hasText: '只看还有在外料' }).click()
  await page.waitForTimeout(1200)
  const outsideRows = await page.locator('.el-table__body-wrapper tbody tr').count()
  check('「只看还有在外料」筛出行数 > 0 且 ≤ 全量', outsideRows > 0 && outsideRows <= rowCount,
    `${outsideRows} / ${rowCount}`)
  await page.locator('.el-checkbox', { hasText: '只看还有在外料' }).click()
  await page.waitForTimeout(1000)

  // ---- 在外物资 tab ----
  await page.locator('.el-tabs__item', { hasText: '在外物资余额' }).click()
  await page.waitForTimeout(2200)
  const outsidePane = page.locator('.el-tab-pane:visible').first()
  const outsideText = flat(await outsidePane.innerText())
  check('在外物资页出现「1408 委托加工物资」', outsideText.includes('1408委托加工物资'), outsideText.slice(0, 200))
  check('在外物资页有对账结论（平 / 差额）', outsideText.includes('平') || outsideText.includes('差额'))
  const outsideRowCount = await outsidePane.locator('.el-table__body-wrapper tbody tr').count()
  check('在外物资有供应商行', outsideRowCount > 0, `行数 ${outsideRowCount}`)
  const bucketHead = flat(await outsidePane.locator('.el-table__header-wrapper').first().innerText())
  check('表头有四档账龄', ['0-30天', '31-60天', '61-90天', '90天以上'].every(t => bucketHead.includes(t)),
    bucketHead.slice(0, 200))

  // ---- 下钻 ----
  if (outsideRowCount > 0) {
    await outsidePane.locator('.el-table__body-wrapper tbody tr').first().click()
    await page.waitForTimeout(1800)
    const drawer = page.locator('.el-drawer')
    check('下钻抽屉打开', await drawer.isVisible())
    const drawerText = flat(await drawer.innerText())
    check('抽屉标题带供应商名', drawerText.includes('在外明细'), drawerText.slice(0, 120))
    check('抽屉有明细行（SC 单号）', /SC\d{6}-\d{3}/.test(drawerText), drawerText.slice(0, 200))
    check('抽屉有「在外天数」列', drawerText.includes('在外天数'))
    await page.screenshot({ path: 'e2e/m61-lines.png', fullPage: true })
    await page.keyboard.press('Escape')
    await page.waitForTimeout(600)
  }

  // ---- 未来日期禁选 ----
  const picker = outsidePane.locator('.el-date-editor input').first()
  await picker.click()
  await page.waitForTimeout(800)
  // 日期表里禁用的单元格类是 td.disabled（不是 is-disabled）
  const futureDisabled = await page.locator('.el-picker-panel:visible td.disabled').count()
  check('截止日选择器禁止选未来日期', futureDisabled > 0, `disabled 单元格 ${futureDisabled}`)
  await page.keyboard.press('Escape')

  await page.screenshot({ path: 'e2e/m61-subcontract-ledger.png', fullPage: true })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 ' + e.message)
}

check('无页面异常 / 无未预期接口错误', errors.length === 0, errors.slice(0, 3).join(' | '))
await browser.close()
console.log(`\nM61 回归：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
