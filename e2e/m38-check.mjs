import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 1100 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

const check = (label, ok, detail = '') => console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)

try {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ---------------------------------------------- 1 客户页：账期列 + 60 天
  await page.goto(BASE + '/base/customers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  let headers = await page.locator('.el-table__header th').allInnerTexts()
  check('客户列表有「账期(天)」列', headers.some(h => h.includes('账期')))
  const custRow = page.locator('.el-table__body-wrapper tbody tr', { hasText: '华东贸易' }).first()
  check('华东贸易账期显示 60', (await custRow.innerText()).includes('60'), (await custRow.innerText()).replace(/\s+/g, ' ').slice(0, 90))

  // ---------------------------------------------- 2 客户编辑表单有账期输入
  await custRow.locator('button:has-text("编辑")').first().click()
  await page.waitForTimeout(900)
  const custFormLabels = await page.locator('.el-dialog:visible .el-form-item__label').allInnerTexts()
  check('客户表单有「账期(天)」', custFormLabels.some(l => l.includes('账期')))
  const custDays = await page.locator('.el-dialog:visible .el-input-number input').evaluateAll(
    els => els.map(e => e.value))
  check('客户表单账期回填 60（整数不带小数）', custDays.includes('60'), custDays.join(','))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)

  // ---------------------------------------------- 3 供应商页：账期列 + 90 天
  await page.goto(BASE + '/base/suppliers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  headers = await page.locator('.el-table__header th').allInnerTexts()
  check('供应商列表有「账期(天)」列', headers.some(h => h.includes('账期')))
  const supRow = page.locator('.el-table__body-wrapper tbody tr', { hasText: '鑫达五金' }).first()
  check('鑫达五金账期显示 90', (await supRow.innerText()).includes('90'), (await supRow.innerText()).replace(/\s+/g, ' ').slice(0, 90))

  // ---------------------------------------------- 4 销售订单表单：账期 + 到期日提示
  await page.goto(BASE + '/sales/orders', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  await page.locator('button:has-text("新建")').first().click()
  await page.waitForTimeout(900)
  const soLabels = await page.locator('.el-dialog:visible .el-form-item__label').allInnerTexts()
  check('销售订单表单有「账期(天)」', soLabels.some(l => l.includes('账期')))
  const soHint = await page.locator('.el-dialog:visible .hint').first().innerText().catch(() => '')
  check('销售订单有到期日说明', soHint.includes('出库日'), soHint)
  const soPlaceholder = await page.locator('.el-dialog:visible .el-input-number input').first().getAttribute('placeholder')
  check('账期留空提示「用客户账期」', (soPlaceholder || '').includes('客户账期'), soPlaceholder || '')
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)

  // ---------------------------------------------- 5 采购订单表单：账期 + 到期日提示
  await page.goto(BASE + '/purchase/orders', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  await page.locator('button:has-text("新建")').first().click()
  await page.waitForTimeout(900)
  const poLabels = await page.locator('.el-dialog:visible .el-form-item__label').allInnerTexts()
  check('采购订单表单有「账期(天)」', poLabels.some(l => l.includes('账期')))
  const poHint = await page.locator('.el-dialog:visible .hint').first().innerText().catch(() => '')
  check('采购订单有到期日说明', poHint.includes('入库日'), poHint)
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)

  // ---------------------------------------------- 6 账龄页：应收两档有数
  await page.goto(BASE + '/report/analysis', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  let bodyText = await page.locator('.report-table').first().innerText().catch(() => '')
  check('账龄默认应收：31-60 有 300', /300/.test(bodyText))
  check('账龄默认应收：61-90 有 200', /200/.test(bodyText))
  const noteText = await page.locator('.note').first().innerText().catch(() => '')
  check('账龄说明改成账期口径', noteText.includes('账期'), noteText.slice(0, 60))

  // 切应付
  await page.locator('label:has-text("应付账龄")').first().click()
  await page.waitForTimeout(1800)
  bodyText = await page.locator('.report-table').first().innerText()
  check('应付账龄：1-30 有 200', /200/.test(bodyText))
  check('应付账龄：90 天以上有 300', /300/.test(bodyText))

  // ---------------------------------------------- 7 无前端报错
  const errEls = await page.locator('.el-message--error').count()
  check('无错误提示组件', errEls === 0, 'count=' + errEls)
  check('无 console/pageerror', errors.length === 0, errors.slice(0, 3).join(' | '))

  await page.screenshot({ path: '/tmp/m38-aging.png', fullPage: false })
  console.log('截图: /tmp/m38-aging.png')
} finally {
  await browser.close()
}
