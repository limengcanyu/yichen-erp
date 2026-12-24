import { chromium } from 'playwright-core'

// M55 回归：期初往来明细（docs/opening-arap-design.md）
// 关键断言：两个 tab 都在、未录入进编辑态、远端搜索客户、保存后只读视图单号/金额/名称正确、
// 与期初凭证差额只提示、重建按钮存在、科目余额 tab 未被改动、侧栏入口可达。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
let arapCalls = 0
page.on('response', async r => {
  if (r.url().includes('/finance/opening/arap')) arapCalls++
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
const flat = (s) => String(s).replace(/\s+/g, '')
const text = async (sel) => flat(await page.locator(sel).first().innerText())

/** 选一个下拉项：只在可见的下拉容器里点（坑 33：body 下会挂着多个 popper） */
async function pickVisibleOption(keyword) {
  const dropdowns = page.locator('.el-select-dropdown')
  const count = await dropdowns.count()
  for (let i = count - 1; i >= 0; i--) {
    const dd = dropdowns.nth(i)
    const box = await dd.boundingBox()
    if (!box || box.height <= 0) continue
    const items = dd.locator('.el-select-dropdown__item')
    const n = await items.count()
    for (let j = 0; j < n; j++) {
      const item = items.nth(j)
      const label = (await item.innerText()).replace(/\s+/g, '')
      if (label.includes(keyword)) { await item.click(); return label }
    }
  }
  return null
}

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 侧栏入口（坑 49：权限 + 路由 + 手写 menus） ----
  let side = await text('.side-menu')
  if (!side.includes('期初余额')) {
    await page.locator('.side-menu').getByText('财务管理', { exact: false }).first().click().catch(() => {})
    await page.waitForTimeout(600)
    side = await text('.side-menu')
  }
  check('侧栏有「期初余额」入口', side.includes('期初余额'), side.slice(0, 120))

  // ---- 进页面 ----
  await page.goto(BASE + '/finance/opening', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)

  const tabs = flat(await page.locator('.el-tabs__header').innerText())
  check('有「科目余额」tab', tabs.includes('科目余额'), tabs)
  check('有「往来明细」tab', tabs.includes('往来明细'), tabs)

  // ---- 科目余额 tab 原样 ----
  const balanceTab = flat(await page.locator('.el-tab-pane').first().innerText())
  check('科目余额 tab 仍显示期初总额 28,000.00', balanceTab.includes('28,000.00'), balanceTab.slice(0, 160))

  // ---- 切到往来明细 ----
  await page.getByRole('tab', { name: '往来明细' }).click()
  await page.waitForTimeout(1200)
  check('切 tab 后调用了期初往来接口', arapCalls > 0, `${arapCalls} 次`)

  const arapPane = flat(await page.locator('.el-tab-pane').nth(1).innerText())
  check('说明含「未清项」', arapPane.includes('未清项'))
  check('说明含「不生成凭证」', arapPane.includes('不生成凭证'))
  check('未录入时进编辑态（有「录入方向」）', arapPane.includes('录入方向'), arapPane.slice(0, 200))

  // ---- 录入应收一行 ----
  const firstRow = page.locator('.el-tab-pane').nth(1).locator('.el-table__body tr').first()
  await firstRow.locator('.el-select').first().click()
  await page.waitForTimeout(600)
  const input = firstRow.locator('.el-select input').first()
  await input.fill('M55')
  await page.waitForTimeout(900)
  const picked = await pickVisibleOption('M55-QC-C1')
  check('远端搜索并选中客户 M55-QC-C1', !!picked, String(picked))
  await page.waitForTimeout(300)

  const amount = firstRow.locator('.el-input-number input').first()
  await amount.fill('3000')
  await amount.blur()
  await page.waitForTimeout(300)

  // ---- 切应付，录一行 ----
  await page.getByText('应付（我欠供应商）').click()
  await page.waitForTimeout(800)
  await page.getByRole('button', { name: '添加一行' }).click()
  await page.waitForTimeout(400)
  const apRow = page.locator('.el-tab-pane').nth(1).locator('.el-table__body tr').first()
  await apRow.locator('.el-select').first().click()
  await page.waitForTimeout(600)
  const apInput = apRow.locator('.el-select input').first()
  await apInput.fill('M55')
  await page.waitForTimeout(900)
  const pickedAp = await pickVisibleOption('M55-QC-S1')
  check('远端搜索并选中供应商 M55-QC-S1', !!pickedAp, String(pickedAp))
  const apAmount = apRow.locator('.el-input-number input').first()
  await apAmount.fill('2000')
  await apAmount.blur()
  await page.waitForTimeout(400)

  const totals = flat(await page.locator('.el-tab-pane').nth(1).locator('.totals').innerText())
  check('编辑态合计：应收 3,000 / 应付 2,000', totals.includes('应收¥3,000.00') && totals.includes('应付¥2,000.00'), totals)
  // 差额提示：期初凭证 1122=8000，明细 3000
  const editPaneText = flat(await page.locator('.el-tab-pane').nth(1).innerText())
  check('编辑态出现与期初凭证的差额提示', editPaneText.includes('与期初凭证'), editPaneText.slice(-200))

  // ---- 保存 ----
  await page.getByRole('button', { name: '保存往来期初' }).click()
  await page.waitForTimeout(2500)
  const savedPane = flat(await page.locator('.el-tab-pane').nth(1).innerText())
  check('保存后进入只读视图（显示启用期间）', savedPane.includes('启用期间'))
  check('只读视图：应收合计 3,000.00', savedPane.includes('3,000.00'), savedPane.slice(0, 200))
  check('只读视图：应付合计 2,000.00', savedPane.includes('2,000.00'))
  check('只读视图：期初单号 QC-YS-001', savedPane.includes('QC-YS-001'))
  check('只读视图：期初单号 QC-YF-001', savedPane.includes('QC-YF-001'))
  check('只读视图：显示客户名称', savedPane.includes('M55验收客户'))
  check('只读视图：显示供应商名称', savedPane.includes('M55验收供应商'))
  check('只读视图：客户未填单据日期时默认用期初日 2026-11-30', savedPane.includes('2026-11-30'), savedPane.slice(-260))
  check('只读视图：客户默认到期日 = 期初日 + 45 天账期 = 2027-01-14', savedPane.includes('2027-01-14'))
  check('只读视图：供应商 15 天账期的到期日 2026-12-15', savedPane.includes('2026-12-15'))
  check('只读视图：出现重建按钮', savedPane.includes('重建往来期初'))
  check('只读视图：差额提示条仍在（明细 3000 vs 1122 8000）', savedPane.includes('与期初凭证'))
  check('差额文案：报「明细少 ¥5,000.00」而不是负数', savedPane.includes('明细少¥5,000.00'), savedPane.slice(-220))

  // ---- 回科目余额 tab，确认没被带坏 ----
  await page.getByRole('tab', { name: '科目余额' }).click()
  await page.waitForTimeout(800)
  const backBalance = flat(await page.locator('.el-tab-pane').first().innerText())
  check('科目余额 tab 关闭前后一致（28,000.00）', backBalance.includes('28,000.00'))

  await page.getByRole('tab', { name: '往来明细' }).click()
  await page.waitForTimeout(800)
  await page.screenshot({ path: 'e2e/m55-opening-arap.png', fullPage: true })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本中断 → ' + String(e && e.message || e).split('\n')[0])
  await page.screenshot({ path: 'e2e/m55-opening-arap-fail.png', fullPage: true }).catch(() => {})
} finally {
  const apiErrors = errors.filter(e => e.startsWith('api'))
  check('无权限 / 业务错误', apiErrors.length === 0, apiErrors.slice(0, 3).join(' | '))
  const jsErrors = errors.filter(e => !e.startsWith('api'))
  check('无前端异常', jsErrors.length === 0, jsErrors.slice(0, 3).join(' | '))
  await browser.close()
  console.log(`\n通过 ${pass} / 失败 ${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
