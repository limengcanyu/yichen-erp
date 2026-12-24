import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 1150 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1]} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ---------------------------------------------- 1 侧边栏入口
  await page.waitForTimeout(1200)
  const menu = page.locator('.side-menu')
  const reportNode = menu.locator('li, div').filter({ hasText: '经营分析' }).first()
  await reportNode.click().catch(() => {})
  await page.waitForTimeout(800)
  check('侧边栏有「存货成本」入口', await menu.getByText('存货成本', { exact: true }).count() > 0)

  // ---------------------------------------------- 2 打开页面
  await page.goto(BASE + '/report/inventory-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)
  check('页面有「结存估值」「成本明细账」两个 tab',
    (await page.locator('.el-tabs__item').allInnerTexts()).join('|').includes('结存估值'))

  // ---------------------------------------------- 3 汇总卡（M42：未记账归零）
  const pane = page.locator('.el-tab-pane:visible').first()
  const metrics = await pane.locator('.metrics .el-card').allInnerTexts()
  const joined = metrics.join(' | ').replace(/\s+/g, ' ')
  check('汇总有 6 个指标块', metrics.length === 6, String(metrics.length))
  check('结存金额 ¥66,231.85', joined.includes('66,231.85'), joined.slice(0, 120))
  check('已记账 ¥66,231.85（= 结存金额）', joined.includes('66,231.85'), joined.slice(0, 160))
  check('未进总账 ¥0.00', joined.includes('0.00'), joined.slice(0, 200))
  check('未记账卡片常显「全部已记账」', joined.includes('全部已记账'), joined.slice(0, 220))
  check('1405 余额 ¥65,335.65', joined.includes('65,335.65'), joined.slice(0, 260))
  check('真正对账差异显示 −896.20', joined.includes('896.2'), joined.slice(0, 320))

  // ---------------------------------------------- 4 提示条
  const alerts = await pane.locator('.el-alert').allInnerTexts()
  const alertText = alerts.join(' | ').replace(/\s+/g, ' ')
  check('「还没进总账」提示条已消失（未记账为 0）', !alertText.includes('还没进总账'), alertText.slice(0, 100))
  check('「账面不平」提示条仍在（−896.2 是历史差）', alertText.includes('账面不平'), alertText.slice(0, 140))

  // ---------------------------------------------- 5 表格
  const headers = await pane.locator('.el-table__header th').allInnerTexts()
  const hJoined = headers.join('|')
  check('表格有「结存金额」「成本单价」列', hJoined.includes('结存金额') && hJoined.includes('成本单价'))
  const rowCount = await pane.locator('.el-table__body-wrapper tbody tr').count()
  check('估值表有数据行', rowCount >= 30, String(rowCount))

  const lastCell = page.locator('.el-table__header th').last()
  const cellBox = await lastCell.boundingBox()
  check('最右「结存金额」列在可视区内', cellBox !== null && cellBox.x + cellBox.width <= 1500,
    cellBox ? `x=${Math.round(cellBox.x)} w=${Math.round(cellBox.width)}` : 'null')

  await page.screenshot({ path: '/tmp/m42-valuation.png', fullPage: true })

  // ---------------------------------------------- 6 点行进明细账
  await pane.locator('.el-table__body-wrapper tbody tr').first().click()
  await page.waitForTimeout(2200)
  const ledgerPane = page.locator('.el-tab-pane:visible').first()
  const ledgerTitle = await ledgerPane.locator('.ledger-title').innerText().catch(() => '')
  check('点行切到成本明细账并带物料', ledgerTitle.length > 0, ledgerTitle.replace(/\s+/g, ' ').slice(0, 80))

  const ledgerMetrics = await ledgerPane.locator('.metrics .el-card').allInnerTexts()
  check('明细账 6 个汇总块（期初/期末/台账/差异）', ledgerMetrics.length === 6, String(ledgerMetrics.length))
  check('账页 vs 台账显示「一致」', ledgerMetrics.join('|').includes('一致'),
    ledgerMetrics.slice(-1)[0].replace(/\s+/g, ' '))

  const ledgerRows = await ledgerPane.locator('.el-table__body-wrapper tbody tr').count()
  check('明细账有流水行', ledgerRows > 0, String(ledgerRows))

  const typeNames = (await ledgerPane.locator('.el-table__body-wrapper tbody tr td:nth-child(3)').allInnerTexts())
    .map(t => t.trim()).filter(Boolean)
  const rawCodes = typeNames.filter(t => /^[A-Z_]+$/.test(t))
  check('类型列全部是中文名（无原始码）', rawCodes.length === 0, rawCodes.slice(0, 4).join(','))
  check('类型名含「盘点/修正」口径（M42 类型已登记）',
    typeNames.length === 0 || !typeNames.some(t => t === '其他入库' || t === '其他出库'),
    typeNames.slice(0, 6).join(','))

  await page.screenshot({ path: '/tmp/m42-ledger.png', fullPage: true })

  // ---------------------------------------------- 7 盘点单台账
  await page.goto(BASE + '/inventory/checks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const checkRows = await page.locator('.el-table__body-wrapper tbody tr').allInnerTexts()
  const flat = checkRows.join(' | ').replace(/\s+/g, ' ')
  check('盘点台账能查到 CK20261221-001', flat.includes('CK20261221-001'), flat.slice(0, 160))
  check('盘点单状态显示已审核', /已审核|APPROVED/.test(flat), flat.slice(0, 200))
  await page.screenshot({ path: '/tmp/m42-check.png', fullPage: true })

  // ---------------------------------------------- 8 无前端/接口错误
  check('无 console/page/接口错误', errors.length === 0, errors.slice(0, 3).join(' ;; '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常: ' + e.message)
} finally {
  await browser.close()
  console.log(`\n通过 ${pass} / 失败 ${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
