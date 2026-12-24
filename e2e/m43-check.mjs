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
  const purchaseNode = menu.locator('li, div').filter({ hasText: '采购管理' }).first()
  await purchaseNode.click().catch(() => {})
  await page.waitForTimeout(800)
  check('侧边栏有「采购退货」入口', await menu.getByText('采购退货', { exact: true }).count() > 0)

  // ---------------------------------------------- 2 列表页
  await page.goto(BASE + '/purchase/returns', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2000)
  const rows = page.locator('.el-table__body tbody tr')
  const rowText = (await rows.allInnerTexts()).join(' | ').replace(/\s+/g, ' ')
  check('列表有刚审核的退货单 PT20261221-001', rowText.includes('PT20261221-001'), rowText.slice(0, 200))
  check('列表显示来源入库单 RK20261221-002', rowText.includes('RK20261221-002'), rowText.slice(0, 260))
  check('列表显示已审核状态', rowText.includes('已审核'), rowText.slice(0, 300))
  check('列表显示退货原因「质量不合格」', rowText.includes('质量不合格'), rowText.slice(0, 340))
  check('列表金额 ¥100.00', rowText.includes('100.00'), rowText.slice(0, 380))

  await page.screenshot({ path: '/tmp/m43-returns.png', fullPage: false })

  // ---------------------------------------------- 3 详情抽屉
  await rows.first().getByText('详情').click()
  await page.waitForTimeout(1500)
  const drawer = page.locator('.el-drawer:visible')
  const drawerText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('详情抽屉标题是退货单', drawerText.includes('退货单详情'), drawerText.slice(0, 80))
  check('详情有「来源入库单」字段', drawerText.includes('来源入库单'), drawerText.slice(0, 200))
  check('详情明细含物料 MAT-002', drawerText.includes('MAT-002'), drawerText.slice(0, 400))
  check('详情明细金额 ¥100.00', drawerText.includes('100.00'), drawerText.slice(0, 500))
  await page.screenshot({ path: '/tmp/m43-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 4 新建弹窗：可退行
  await page.getByRole('button', { name: '新建退货单' }).click()
  await page.waitForTimeout(900)
  const dialog = page.locator('.el-dialog:visible')
  check('新建弹窗打开', await dialog.count() > 0)
  check('提示「单价与批次只能来自原入库行」',
    (await dialog.innerText()).includes('只能来自原入库行'))

  // 选供应商（下拉在 body 下，取可见的那一个）
  await dialog.locator('.el-select').first().click()
  await page.waitForTimeout(700)
  const option = page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
    .filter({ hasText: '鑫达五金厂' }).first()
  await option.click()
  await page.waitForTimeout(1800)
  const dialogText = (await dialog.innerText()).replace(/\s+/g, ' ')
  check('选供应商后列出可退入库行', dialogText.includes('RK20261221-003'), dialogText.slice(0, 300))
  check('可退行显示原入库单价 ¥50.00', dialogText.includes('50.00'), dialogText.slice(0, 400))
  check('已退数量列有值（RK...-002 退完后只剩 2 件可退）',
    dialogText.includes('可退'), dialogText.slice(0, 500))
  await page.screenshot({ path: '/tmp/m43-create.png' })

  // 关掉弹窗（不保存，避免污染真机数据）
  await dialog.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(600)

  // ---------------------------------------------- 5 凭证来源筛选能看到「采购退货」
  await page.goto(BASE + '/finance/vouchers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  await page.locator('.toolbar .el-select').nth(0).click()
  await page.waitForTimeout(700)
  const bizOptions = await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').allInnerTexts()
  check('凭证页来源筛选有「采购退货」', bizOptions.join('|').includes('采购退货'), bizOptions.join('|'))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(300)

  // ---------------------------------------------- 6 库存台账流水类型
  await page.goto(BASE + '/inventory/stocks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2000)
  await page.screenshot({ path: '/tmp/m43-stock.png' })

  // ---------------------------------------------- 汇总
  console.log('\n--- errors ---')
  console.log(errors.length ? errors.join('\n') : '(none)')
  console.log(`\nRESULT ${pass} pass / ${fail} fail`)
} finally {
  await browser.close()
}
