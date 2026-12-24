import { chromium } from 'playwright-core'

// M62 回归：委外加工费结算（docs/subcontract-settlement-design.md）
// 关键断言：第三个 tab「加工费结算」存在且懒加载；指标卡三值（应计 50 / 已付 20 / 未付 30）与真机核销一致；
// 「最早到期」未逾期也要有值（真机踩过整列空白）；点行下钻抽屉带应付单号 + 推算标记；
// 「只看未付」筛选、截止日回退到收货日前 → 行数 0（时点重放）；未来日期禁选；
// 采购委外详情抽屉显示「已计 / 已付 / 未付 / 最早到期」；无接口异常。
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

  // ---- 侧栏入口（坑 49：路由 + 手写侧栏两处；M62 没新增页面，复用「委外台账」） ----
  check('侧栏仍有「委外台账」入口', (await page.locator('.el-menu-item', { hasText: '委外台账' }).count()) > 0)

  await page.goto(BASE + '/report/subcontract', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const tabTexts = flat(await page.locator('.el-tabs__header').innerText())
  check('三个 tab 齐全（台账 / 在外物资 / 加工费结算）',
    tabTexts.includes('单据台账') && tabTexts.includes('在外物资余额') && tabTexts.includes('加工费结算'), tabTexts)

  // ---- 切到加工费结算 ----
  await page.locator('.el-tabs__item', { hasText: '加工费结算' }).click()
  await page.waitForTimeout(2000)
  const pane = page.locator('.el-tab-pane:visible').first()
  const paneText = flat(await pane.innerText())

  const cards = flat(await pane.locator('.metrics').first().innerText())
  // M63 起指标卡从 4 张扩到 5 张（多「已开票 / 未开票」，其中逾期收进未付卡）
  check('指标卡五张（应计 / 已开票 / 未开票 / 已付 / 未付）',
    ['应计加工费', '已开票', '未开票', '已付', '未付', '其中逾期'].every(t => cards.includes(t)),
    cards.slice(0, 220))
  check('应计 ¥50.00（真机 SCR202612-001 加工费）', cards.includes('¥50.00'), cards.slice(0, 260))
  check('已付 ¥20.00（真机部分核销）', cards.includes('¥20.00'), cards.slice(0, 260))
  check('未付 ¥30.00', cards.includes('¥30.00'), cards.slice(0, 260))
  check('体检黄条不出现（healthy=true）', !paneText.includes('账目体检发现单笔异常'))

  const rows = pane.locator('.el-table__body-wrapper tbody tr')
  const rowCount = await rows.count()
  check('结算表只有 1 个供应商行（0 加工费的供应商不占位）', rowCount === 1, `行数 ${rowCount}`)
  const head = flat(await pane.locator('.el-table__header-wrapper').first().innerText())
  check('表头含 应计 / 已开票 / 未开票 / 已付 / 未付 / 逾期未付 / 最长逾期 / 最早到期',
    ['应计', '已开票', '未开票', '已付', '未付', '逾期未付', '最长逾期', '最早到期'].every(t => head.includes(t)),
    head.slice(0, 260))

  const firstRow = flat(await rows.first().innerText())
  check('行内供应商名回填（不是 ID:xxx）', !/ID:\d+/.test(firstRow) && /[\u4e00-\u9fa5]{2,}/.test(firstRow),
    firstRow.slice(0, 120))
  check('未逾期也显示最早到期 2027-01-23', firstRow.includes('2027-01-23'), firstRow.slice(0, 200))
  check('最长逾期显示「—」（未到期）', firstRow.includes('—'))

  // ---- 下钻抽屉 ----
  await rows.first().click()
  await page.waitForTimeout(1800)
  const drawer = page.locator('.el-drawer:visible').last()
  check('下钻抽屉打开', await drawer.isVisible())
  const drawerText = flat(await drawer.innerText())
  check('抽屉标题带供应商名', drawerText.includes('分析测试供应商'), drawerText.slice(0, 100))
  check('抽屉列含 应付单号 / 到期日 / 逾期 / 标记',
    ['应付单号', '到期日', '逾期', '标记'].every(t => drawerText.includes(t)))
  check('抽屉出现收货单号 SCR202612-001', /SCR\d{6}-\d{3}/.test(drawerText), drawerText.slice(0, 200))
  check('历史应付标「推算」到期日', drawerText.includes('推算'))
  check('抽屉出现应付单号 YF', /YF\d{6,8}-\d{3}/.test(drawerText), drawerText.slice(0, 240))
  check('抽屉 0 加工费的收货单标「无加工费」', drawerText.includes('无加工费'))
  await page.screenshot({ path: 'e2e/m62-settlement-lines.png', fullPage: true })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---- 只看未付 ----
  await page.locator('.el-checkbox', { hasText: '只看未付' }).click()
  await page.waitForTimeout(1200)
  const onlyUnpaidRows = await pane.locator('.el-table__body-wrapper tbody tr').count()
  check('「只看未付」仍留 1 行（未付 30）', onlyUnpaidRows === 1, `行数 ${onlyUnpaidRows}`)
  await page.locator('.el-checkbox', { hasText: '只看未付' }).click()
  await page.waitForTimeout(1000)

  // ---- 时点重放：截止日早于收货日 → 没有应计 ----
  const picker = pane.locator('.el-date-editor input').first()
  await picker.fill('2026-12-01')
  await picker.press('Enter')
  await page.waitForTimeout(1500)
  const asOfRows = await pane.locator('.el-table__body-wrapper tbody tr').count()
  const asOfCards = flat(await pane.locator('.metrics').first().innerText())
  check('截止日回退到收货日之前 → 表为空', asOfRows === 0, `行数 ${asOfRows}`)
  check('同一时点指标卡应计归零', asOfCards.includes('¥0.00'), asOfCards.slice(0, 200))

  // 回到今天
  await picker.fill('2026-12-24')
  await picker.press('Enter')
  await page.waitForTimeout(1500)
  check('截止日回到今天后行数恢复 1', (await pane.locator('.el-table__body-wrapper tbody tr').count()) === 1)

  // ---- 未来日期禁选 ----
  await picker.click()
  await page.waitForTimeout(800)
  const futureDisabled = await page.locator('.el-picker-panel:visible td.disabled').count()
  check('截止日禁止选未来', futureDisabled > 0, `disabled 单元格 ${futureDisabled}`)
  await page.keyboard.press('Escape')
  await page.waitForTimeout(400)

  await page.screenshot({ path: 'e2e/m62-settlement.png', fullPage: true })

  // ---- 采购委外详情：已计 / 已付 / 未付 / 最早到期 ----
  await page.goto(BASE + '/purchase/subcontracts', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const scRows = page.locator('.el-table__body-wrapper tbody tr')
  check('委外加工列表有数据行', (await scRows.count()) > 0, `行数 ${await scRows.count()}`)
  await page.locator('.el-table__body-wrapper tbody tr').first().locator('button', { hasText: '详情' }).click()
  await page.waitForTimeout(1500)
  const scDrawer = page.locator('.el-drawer:visible').last()
  const scText = flat(await scDrawer.innerText())
  check('委外详情有「已计加工费」（不是已付）', scText.includes('已计加工费'), scText.slice(0, 160))
  check('委外详情有 已付 / 未付 / 最早到期 / 应付单号',
    ['已付加工费', '未付加工费', '最早到期', '应付单号'].every(t => scText.includes(t)))
  await page.keyboard.press('Escape')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 ' + e.message)
}

check('无页面异常 / 无未预期接口错误', errors.length === 0, errors.slice(0, 3).join(' | '))
await browser.close()
console.log(`\nM62 回归：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
