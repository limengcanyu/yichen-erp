import { chromium } from 'playwright-core'

// M49-B 回归：库存流水「交易类型」中文名（COST_ADJ 成本重估 / 六个状态转移），
// 批次页流水同理；以及报价单可空字段清空（有效期 → 长期有效、备注清空）在页面上的表现。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1150 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 60)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const tableText = async (n = 0) => (await page.locator('.el-table__body').nth(n).innerText()).replace(/\s+/g, ' ')

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1200)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 库存流水抽屉：交易类型中文名（COST_ADJ 在 MAT-002 / MES-E2E-001 上）----
  await page.goto(BASE + '/inventory/stocks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const targetRow = page.locator('.el-table__body tbody tr').filter({ hasText: 'MAT-002' }).first()
  check('库存页能定位 MAT-002（有成本重估流水的物料）', await targetRow.count() > 0, '')
  if (await targetRow.count()) {
    await targetRow.getByRole('button', { name: '流水' }).click()
    await page.waitForTimeout(1200)
    const drawerText = (await page.locator('.el-drawer:visible').innerText()).replace(/\s+/g, ' ')
    check('流水抽屉显示「成本重估」而不是 COST_ADJ', drawerText.includes('成本重估'), drawerText.slice(0, 200))
    check('流水抽屉不再出现原始码 COST_ADJ', !drawerText.includes('COST_ADJ'))
    await page.keyboard.press('Escape')
    await page.waitForTimeout(600)
  }

  // ---- 状态转移中文名：MAT-001 的 DEFAULT 批次上有 UN_TO_QC / QC_TO_UN ----
  await page.goto(BASE + '/inventory/stocks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const mat1Row = page.locator('.el-table__body tbody tr').filter({ hasText: 'MAT-001' }).first()
  let transText = ''
  if (await mat1Row.count()) {
    await mat1Row.getByRole('button', { name: '流水' }).click()
    await page.waitForTimeout(1500)
    transText = (await page.locator('.el-drawer:visible').innerText()).replace(/\s+/g, ' ')
  }
  check('流水抽屉显示状态转移中文名（如「非限制转质检」）',
    /非限制转质检|质检转非限制|非限制转冻结/.test(transText), transText.slice(0, 200))
  check('流水抽屉不再出现原始码 UN_TO_QC / QC_TO_UN',
    !transText.includes('UN_TO_QC') && !transText.includes('QC_TO_UN'))

  // ---- 采购报价单：有效期「有值 → 清空」在页面上真的落地（M49 双字段显式 set）----
  // 用 PQ20261222-004（真机草稿、长期有效）做来回：设 2027-01-31 → 列表显示日期 → 清空 → 列表回到「长期有效」
  const DRAFT_NO = 'PQ20261222-004'
  await page.goto(BASE + '/purchase/quotations', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const draftRow = page.locator('.el-table__body tbody tr').filter({ hasText: DRAFT_NO }).first()
  check('采购报价页能定位草稿 ' + DRAFT_NO, await draftRow.count() > 0, '')

  const setValidUntil = async (value) => {
    await page.locator('.el-table__body tbody tr').filter({ hasText: DRAFT_NO }).first()
      .getByRole('button', { name: '编辑' }).click()
    await page.waitForTimeout(900)
    const input = page.locator('.el-dialog:visible').locator('input').nth(2) // 单据日期 / 有效期至 顺序固定
    await input.click()
    await input.fill(value)
    await page.keyboard.press('Enter')
    await page.waitForTimeout(300)
    await page.locator('.el-dialog:visible').getByRole('button', { name: '保存' }).click()
    await page.waitForTimeout(1500)
  }

  await setValidUntil('2027-01-31')
  const afterSetCell = await page.locator('.el-table__body tbody tr').filter({ hasText: DRAFT_NO }).first().innerText()
  check('设置有效期后该行显示 2027-01-31',
    afterSetCell.includes('2027-01-31'), afterSetCell.replace(/\s+/g, ' ').slice(0, 160))

  // 清空：点日期框上的清除按钮（el-date-picker 的 clear icon）
  await page.locator('.el-table__body tbody tr').filter({ hasText: DRAFT_NO }).first()
    .getByRole('button', { name: '编辑' }).click()
  await page.waitForTimeout(900)
  const clearIcon = page.locator('.el-dialog:visible .el-date-editor .el-input__icon.el-range__close-icon, .el-dialog:visible .el-date-editor .clear-icon').nth(0)
  if (await clearIcon.count()) {
    await clearIcon.click()
  } else {
    const input = page.locator('.el-dialog:visible').locator('input').nth(2)
    await input.click()
    await input.fill('')
    await page.keyboard.press('Enter')
  }
  await page.waitForTimeout(400)
  await page.locator('.el-dialog:visible').getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1800)
  const draftCell = await page.locator('.el-table__body tbody tr').filter({ hasText: DRAFT_NO }).first().innerText()
  check('清空有效期后该行显示「长期有效」', draftCell.includes('长期有效'), draftCell.replace(/\s+/g, ' ').slice(0, 160))
  check('清空后不再残留 2027-01-31', !draftCell.includes('2027-01-31'))

  check('无前端异常', errors.length === 0, errors.slice(0, 3).join(' | '))
} finally {
  await browser.close()
  console.log(`\n== M49-B: pass=${pass} fail=${fail} ==`)
  if (fail > 0) process.exit(1)
}
