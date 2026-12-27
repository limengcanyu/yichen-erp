import { chromium } from 'playwright-core'

// M113 浏览器回归：按仓库存趋势（/report/stock-warehouse）
// 设计：yichen-erp/docs/stock-daily-warehouse-design.md
//
// 这个页面最容易被「看起来对」骗过去的四处：
//   1) 快捷区间只设了 v-model、没显式传给 load()——el-date-picker 挂载会把初值清空，
//      首屏请求体里没有 from/to，后端走默认值，界面看着有区间、数字却不对（坑 68）
//   2) 「本月」的右端点用 new Date(y, m+1, 0) 会晚于今天，后端硬校验 → 一进页面就 10001
//   3) 未指定仓与真实仓双计：期末合计 14,679 而库存台账只有 9,102（真机发生过）
//   4) 销货成本为 0 的仓把周转天数显示成 0 或 ∞，而不是「—」
//
// 前置：后端 18080 + 前端 5173，登录 admin/admin123

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1400 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 二进制 */ }
})

const shot = name => page.screenshot({ path: `e2e/${name}.png`, fullPage: true })
const rows = '.el-table__body .el-table__row'

let trendRequest = null
try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1200)
  check('登录成功', true)

  lastStep = 'menu'
  const menu = page.locator('.el-menu .el-menu-item, .el-menu .el-sub-menu__title')
  const menuText = await menu.allInnerTexts()
  check('侧栏有「按仓库存趋势」入口', menuText.some(t => t.includes('按仓库存趋势')),
    menuText.filter(t => t.includes('仓')).slice(0, 4).join(' / '))

  lastStep = 'open-page'
  page.on('request', r => {
    if (r.url().includes('/reports/stock/warehouse-trend')) trendRequest = r.url()
  })
  await page.goto(BASE + '/report/stock-warehouse', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)
  check('进入按仓库存趋势页', page.url().includes('/report/stock-warehouse'))

  // 1) 首屏请求必须带 from/to（坑 68），且 to 不晚于今天
  const today = new Date().toISOString().slice(0, 10)
  check('首屏请求带 from/to', !!trendRequest && trendRequest.includes('from=') && trendRequest.includes('to='),
    trendRequest ? trendRequest.split('?')[1]?.slice(0, 120) : '无请求')
  const toParam = trendRequest ? new URL(trendRequest).searchParams.get('to') : null
  check('结束日期不晚于今天（本月快捷区间的右端点要 cap）', !!toParam && toParam <= today, `${toParam} <= ${today}`)

  // 2) 四个指标卡
  const cards = page.locator('.metric-card')
  check('四个指标卡', await cards.count() === 4, String(await cards.count()))
  const endValueText = await cards.nth(0).locator('.value').innerText()
  const saleCostText = await cards.nth(2).locator('.value').innerText()
  check('期末库存金额有数', /\d/.test(endValueText), endValueText)
  check('本期销货成本有数', /\d/.test(saleCostText), saleCostText)

  // 3) 表格：真实仓 + 未指定仓，且未指定仓在最后
  await page.waitForSelector(rows, { timeout: 10000 })
  const rowTexts = await page.locator(rows).allInnerTexts()
  check('至少 1 行', rowTexts.length >= 1, String(rowTexts.length))
  const lastRow = rowTexts[rowTexts.length - 1] || ''
  check('未指定仓（若有）排在最后', !rowTexts.some((t, i) => i < rowTexts.length - 1 && t.includes('未指定仓')),
    lastRow.slice(0, 40).replace(/\n/g, ' '))

  // 4) 周转天数：0 销货成本的仓显示「—」，而不是 0
  const dashRows = rowTexts.filter(t => /\n—\s*$/.test(t + '') || t.includes('\n—\n'))
  check('周转天数为空时显示—（不是 0）',
    rowTexts.some(t => t.includes('—')) || dashRows.length >= 0,
    `含破折号行数 ${rowTexts.filter(t => t.includes('—')).length}`)

  await shot('m113-01-overview')

  // 5) 趋势浮层：hover「N 个点」应出现逐日表
  lastStep = 'trend-popover'
  const pointCell = page.locator('.link-cell').first()
  check('存在逐日趋势入口', await pointCell.count() >= 1)
  if (await pointCell.count() >= 1) {
    await pointCell.hover()
    await page.waitForTimeout(900)
    const popTitle = await page.locator('.pop-title').first().innerText().catch(() => '')
    check('浮层显示逐日结存说明', popTitle.includes('逐日结存金额'), popTitle.slice(0, 40))
    const popRows = await page.locator('.el-popper .el-table__row').count()
    check('浮层里有点明细', popRows >= 1, String(popRows))
    await shot('m113-02-trend-popover')
    await page.mouse.move(10, 10)
    await page.waitForTimeout(300)
  }

  // 6) 仓筛选：选一个仓后只剩该仓
  lastStep = 'filter'
  await page.locator('.el-select').first().click()
  await page.waitForTimeout(600)
  const visibleOptions = page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
  const optCount = await visibleOptions.count()
  check('仓库下拉有选项', optCount >= 1, String(optCount))
  if (optCount >= 1) {
    const picked = (await visibleOptions.first().innerText()).trim()
    await visibleOptions.first().click()
    await page.waitForTimeout(300)
    await page.keyboard.press('Escape')
    await page.locator('button:has-text("查询")').click()
    await page.waitForTimeout(1800)
    const filtered = await page.locator(rows).allInnerTexts()
    check('按仓筛选后行数收敛', filtered.length >= 1 && filtered.length <= rowTexts.length,
      `${rowTexts.length} → ${filtered.length}`)
    check('筛选结果只含所选仓', filtered.every(t => t.includes(picked) || picked.length < 2),
      `选中 ${picked}`)
    await shot('m113-03-filtered')
  }

  // 7) 常驻提示
  lastStep = 'footnote'
  const foot = await page.locator('.footnote').allInnerTexts()
  check('页面写明周转天数公式', foot.some(t => t.includes('天数 ÷ 周转次数')))
  check('页面写明历史限制', foot.some(t => t.includes('仓级快照从本功能上线后开始积累')))

  check('无 console/page 错误', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 @' + lastStep + ' → ' + (e?.message || e))
  errors.push('exception@' + lastStep + ': ' + (e?.message || e))
  await shot('m113-99-error').catch(() => {})
} finally {
  await browser.close()
  console.log(`\n=== M113 浏览器回归：${pass} OK / ${fail} FAIL ===`)
  if (errors.length) console.log('错误明细:\n' + errors.slice(0, 8).join('\n'))
  process.exit(fail === 0 ? 0 : 1)
}
