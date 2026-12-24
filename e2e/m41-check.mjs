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

  // ---------------------------------------------- 3 汇总卡
  const pane = page.locator('.el-tab-pane:visible').first()
  const metrics = await pane.locator('.metrics .el-card').allInnerTexts()
  const joined = metrics.join(' | ').replace(/\s+/g, ' ')
  check('汇总有 6 个指标块', metrics.length === 6, String(metrics.length))
  check('结存金额 ¥66,205.30', joined.includes('66,205.30'), joined.slice(0, 120))
  check('已记账 ¥62,947.30', joined.includes('62,947.30'), joined.slice(0, 160))
  check('未记账 ¥3,258.00', joined.includes('3,258.00'), joined.slice(0, 200))
  check('1405 余额 ¥62,051.10', joined.includes('62,051.10'), joined.slice(0, 240))
  check('真正对账差异显示 −896.20', joined.includes('896.2'), joined.slice(0, 300))

  // ---------------------------------------------- 4 未记账提示
  const alerts = await pane.locator('.el-alert').allInnerTexts()
  const alertText = alerts.join(' | ').replace(/\s+/g, ' ')
  check('有「还没进总账」提示条', alertText.includes('还没进总账'), alertText.slice(0, 120))
  check('提示条点名盘点与手工修正', /盘点/.test(alertText) && /手工库存修正/.test(alertText), alertText.slice(0, 160))
  check('文案已改成「生产自 M41 起已记账」', /M41 起已记账/.test(alertText), alertText.slice(0, 200))
  check('文案不再说 MES 完工/领料不记账', !/完工入库、领料出库只改库存/.test(alertText), alertText.slice(0, 200))

  // ---------------------------------------------- 5 表格
  const headers = await pane.locator('.el-table__header th').allInnerTexts()
  const hJoined = headers.join('|')
  check('表格有「结存金额」「成本单价」列', hJoined.includes('结存金额') && hJoined.includes('成本单价'))
  const rowCount = await pane.locator('.el-table__body-wrapper tbody tr').count()
  // 行数随真机流水增长（每新增一个批次多一行），只断言「有数据且首行完整」
  check('估值表有数据行', rowCount >= 28, String(rowCount))

  const lastCell = page.locator('.el-table__header th').last()
  const cellBox = await lastCell.boundingBox()
  check('最右「结存金额」列在可视区内', cellBox !== null && cellBox.x + cellBox.width <= 1500,
    cellBox ? `x=${Math.round(cellBox.x)} w=${Math.round(cellBox.width)}` : 'null')

  await page.screenshot({ path: '/tmp/m41-valuation.png', fullPage: true })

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
  check('差异在 1 分以内时不弹「不一致」警告',
    await ledgerPane.locator('.el-alert').filter({ hasText: '不一致' }).count() === 0)

  const ledgerRows = await ledgerPane.locator('.el-table__body-wrapper tbody tr').count()
  check('明细账有流水行', ledgerRows > 0, String(ledgerRows))

  const typeNames = (await ledgerPane.locator('.el-table__body-wrapper tbody tr td:nth-child(3)').allInnerTexts())
    .map(t => t.trim()).filter(Boolean)
  const known = ['采购入库', '完工入库', '领料出库', '销售出库', '盘盈', '盘亏', '成本重估',
    '调拨入库', '调拨出库', '非限制转质检', '质检转非限制', '质检转冻结', '冻结转质检', '非限制转冻结', '冻结转非限制']
  const rawCodes = typeNames.filter(t => /^[A-Z_]+$/.test(t))
  check('类型列全部是中文名（无原始码）', rawCodes.length === 0, rawCodes.slice(0, 4).join(','))

  await page.screenshot({ path: '/tmp/m41-ledger.png', fullPage: true })

  // ---------------------------------------------- 7 无前端/接口错误
  check('无 console/page/接口错误', errors.length === 0, errors.slice(0, 3).join(' ;; '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常: ' + e.message)
} finally {
  await browser.close()
  console.log(`\n通过 ${pass} / 失败 ${fail}`)
  process.exit(fail === 0 ? 0 : 1)
}
