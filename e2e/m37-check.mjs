import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 1100 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

try {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ---------------------------------------------- 1 应收页：补账按钮
  await page.goto(BASE + '/finance/receivables', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const backfillBtn = page.locator('button:has-text("历史补账")')
  console.log('[1] 「历史补账」按钮:', (await backfillBtn.count()) > 0 ? '存在' : '缺失')

  // ---------------------------------------------- 2 核销记录抽屉：凭证号列
  // 列表里并非每条应收都有核销记录，逐行找第一条有记录的
  const rows = page.locator('.el-table__body-wrapper tbody tr')
  const rowCount = Math.min(await rows.count(), 10)
  let found = false
  for (let i = 0; i < rowCount && !found; i++) {
    const btn = rows.nth(i).locator('button:has-text("核销记录")')
    if (!(await btn.count())) continue
    await btn.click()
    await page.waitForTimeout(900)
    const bodyRows = page.locator('.el-drawer:visible .el-table__body tr')
    if (await bodyRows.count()) {
      found = true
      const drawerTitle = (await page.locator('.el-drawer:visible .el-drawer__title').innerText()).trim()
      const headers = await page.locator('.el-drawer:visible .el-table__header th').allInnerTexts()
      const firstRow = await bodyRows.first().innerText()
      console.log('[2] 抽屉标题:', drawerTitle)
      console.log('[2] 列:', headers.map(h => h.trim()).join(' | '))
      console.log('[2] 首行:', firstRow.replace(/\s+/g, ' '))
      console.log('[2] 含 PZ 凭证号:', /PZ\d{8}-\d{3}/.test(firstRow) ? '是' : '否')
      console.log('[2] 出现「未记账」标签:', /未记账/.test(firstRow) ? '是（异常）' : '否')
      await page.screenshot({ path: '/tmp/m37-settlement-history.png', fullPage: true })
      await page.keyboard.press('Escape')
      await page.waitForTimeout(600)
      break
    }
    await page.keyboard.press('Escape')
    await page.waitForTimeout(400)
  }
  if (!found) console.log('[2] 前 10 条应收均无核销记录，跳过')

  // ---------------------------------------------- 3 核销弹窗：科目提示 + 方式三项
  const settleBtn = page.locator('button:has-text("收款核销")').first()
  if (await settleBtn.count()) {
    await settleBtn.click()
    await page.waitForTimeout(900)
    const hint = await page.locator('.el-dialog .hint').innerText().catch(() => '(无提示)')
    const labels = await page.locator('.el-dialog .el-form-item__label').allInnerTexts()
    console.log('[3] 弹窗提示:', hint.trim())
    console.log('[3] 表单项:', labels.map(l => l.trim()).join(' | '))
    // 打开「方式」下拉，确认 3 项
    await page.locator('.el-dialog .el-select').first().click()
    await page.waitForTimeout(600)
    const opts = await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').allInnerTexts()
    console.log('[3] 结算方式选项:', opts.join(' / '))
    await page.screenshot({ path: '/tmp/m37-settle-dialog.png', fullPage: true })
    await page.keyboard.press('Escape')
    await page.locator('.el-dialog button:has-text("取消")').first().click().catch(() => {})
    await page.waitForTimeout(500)
  } else {
    console.log('[3] 无未结应收，跳过核销弹窗检查')
  }

  // ---------------------------------------------- 4 应付页同样有补账按钮
  await page.goto(BASE + '/finance/payables', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  console.log('[4] 应付页「历史补账」按钮:',
    (await page.locator('button:has-text("历史补账")').count()) > 0 ? '存在' : '缺失')

  // ---------------------------------------------- 5 现金流量表：核销后应有真数
  await page.goto(BASE + '/finance/cash-flow', { waitUntil: 'networkidle' })
  await page.waitForSelector('table.flow', { timeout: 15000 })
  await page.waitForTimeout(1200)
  const inputs = page.locator('.el-date-editor input')
  await inputs.nth(0).fill('2026-12-01')
  await inputs.nth(1).fill('2026-12-31')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1500)
  const flowText = await page.locator('table.flow').innerText()
  const hasSale = /销售商品、提供劳务收到的现金\s*¥?\s*250/.test(flowText.replace(/\n/g, ' '))
  const hasBuy = /购买商品、接受劳务支付的现金\s*\(?¥?\s*157/.test(flowText.replace(/\n/g, ' '))
  console.log('[5] 销售收现 250:', hasSale ? '有' : '无')
  console.log('[5] 购货付现 -157.5:', hasBuy ? '有' : '无')
  const foot = await page.locator('tfoot tr').allInnerTexts()
  console.log('[5] 底部:', foot.map(f => f.replace(/\s+/g, ' ')).join(' | '))
  await page.screenshot({ path: '/tmp/m37-cashflow.png', fullPage: true })

  console.log('[!] 错误提示 =', await page.locator('.el-message--error').count())
  console.log('[!] console/pageerror =', errors.length ? errors.slice(0, 5) : '无')
} finally {
  await browser.close()
}
