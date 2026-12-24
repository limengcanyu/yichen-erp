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

  // ---------------------------------------------- 1 侧边栏入口（坑 49：菜单真值在 Index.vue）
  await page.waitForTimeout(1200)
  const menu = page.locator('.side-menu')
  const salesNode = menu.locator('li, div').filter({ hasText: '销售管理' }).first()
  await salesNode.click().catch(() => {})
  await page.waitForTimeout(800)
  check('侧边栏有「销售退货单」入口', await menu.getByText('销售退货单', { exact: true }).count() > 0)

  // ---------------------------------------------- 2 列表页
  await page.goto(BASE + '/sales/returns', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)
  const rows = page.locator('.el-table__body tbody tr')
  const rowText = (await rows.allInnerTexts()).join(' | ').replace(/\s+/g, ' ')
  check('列表有退货单 XT20261222-001', rowText.includes('XT20261222-001'), rowText.slice(0, 200))
  check('列表显示来源出库单 SD20261221-002', rowText.includes('SD20261221-002'), rowText.slice(0, 260))
  check('列表显示已审核状态', rowText.includes('已审核'), rowText.slice(0, 300))
  check('列表显示原因「质量不合格」', rowText.includes('质量不合格'), rowText.slice(0, 340))
  check('列表表头有「退货成本」列', rowText.includes('退货成本') || (await page.locator('.el-table__header').innerText()).includes('退货成本'))
  check('列表金额 ¥100.00 与成本 ¥13.28', rowText.includes('100.00') && rowText.includes('13.28'), rowText.slice(0, 420))

  await page.screenshot({ path: '/tmp/m44-returns.png', fullPage: false })

  // ---------------------------------------------- 3 详情抽屉
  await rows.first().getByText('详情').click()
  await page.waitForTimeout(1600)
  const drawer = page.locator('.el-drawer:visible')
  const drawerText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('详情抽屉标题是退货单', drawerText.includes('退货单详情'), drawerText.slice(0, 80))
  check('详情有「来源出库单」字段', drawerText.includes('来源出库单'), drawerText.slice(0, 200))
  check('详情区分「退货金额（冲应收）」与「退货成本」',
    drawerText.includes('退货金额') && drawerText.includes('退货成本'), drawerText.slice(0, 400))
  check('详情明细含物料 MAT-001', drawerText.includes('MAT-001'), drawerText.slice(0, 500))
  check('详情明细有成本单价 13.28', drawerText.includes('13.28'), drawerText.slice(0, 600))
  await page.screenshot({ path: '/tmp/m44-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 4 新建弹窗：按出库单挑可退行
  await page.getByRole('button', { name: '新建退货单' }).click()
  await page.waitForTimeout(900)
  const dialog = page.locator('.el-dialog:visible')
  check('新建弹窗打开', await dialog.count() > 0)
  check('提示「售价与批次只能来自原出库行」',
    (await dialog.innerText()).includes('只能来自原出库行'))

  // 选来源出库单（下拉渲染在 body 下，取可见的那个）
  await dialog.locator('.el-select').first().click()
  await page.waitForTimeout(800)
  const option = page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
    .filter({ hasText: 'SD20261221-002' }).first()
  await option.click()
  await page.waitForTimeout(1800)
  const dialogText = (await dialog.innerText()).replace(/\s+/g, ' ')
  check('选中出库单后列出可退行', dialogText.includes('SD20261221-002'), dialogText.slice(0, 300))
  check('可退行显示原售价 ¥100.00', dialogText.includes('100.00'), dialogText.slice(0, 400))
  check('可退行显示已退 1 / 可退 1', dialogText.includes('已退') && dialogText.includes('可退'), dialogText.slice(0, 500))
  check('客户与仓库由出库单带出（只读展示）', dialogText.includes('客户') && dialogText.includes('退货仓'), dialogText.slice(0, 600))
  await page.screenshot({ path: '/tmp/m44-create.png' })

  // 关掉弹窗（不保存，避免污染真机数据）
  await dialog.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(600)

  // ---------------------------------------------- 5 凭证来源筛选能看到「销售退货」
  await page.goto(BASE + '/finance/vouchers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  await page.locator('.toolbar .el-select').nth(0).click()
  await page.waitForTimeout(700)
  const bizOptions = await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').allInnerTexts()
  check('凭证页来源筛选有「销售退货」', bizOptions.join('|').includes('销售退货'), bizOptions.join('|'))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(300)
  // 选上「销售退货」后应能筛出 XT 单对应的凭证
  await page.locator('.toolbar .el-select').nth(0).click()
  await page.waitForTimeout(600)
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
    .filter({ hasText: '销售退货' }).first().click()
  await page.waitForTimeout(1800)
  const vText = (await page.locator('.el-table__body').innerText()).replace(/\s+/g, ' ')
  check('凭证列表能筛出 XT20261222-001 的凭证', vText.includes('XT20261222-001'), vText.slice(0, 240))
  await page.screenshot({ path: '/tmp/m44-voucher.png' })

  // ---------------------------------------------- 6 库存台账页可打开（SALE_RET 中文名）
  await page.goto(BASE + '/inventory/stocks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2000)
  const stockText = (await page.locator('body').innerText()).replace(/\s+/g, ' ')
  check('库存台账页正常渲染（无报错）', stockText.includes('库存'), stockText.slice(0, 120))
  await page.screenshot({ path: '/tmp/m44-stock.png' })

  // ---------------------------------------------- 汇总
  console.log('\n--- errors ---')
  console.log(errors.length ? errors.join('\n') : '(none)')
  console.log(`\nRESULT ${pass} pass / ${fail} fail`)
} finally {
  await browser.close()
}
