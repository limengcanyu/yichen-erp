import { chromium } from 'playwright-core'

// M84 回归：应收按业务员（客户归属 / 订单签单人 / 应收快照 / 账龄分组）—— yichen-erp/docs/arap-salesman-aging-design.md
//
// 真机基线（2026-12-25 造数后）：
//   CUST-001 华东贸易 归属业务员已改为「李四」；应收 YS20261225-002 仍是「张三」、-003 是「李四」
//   YS20261225-004（CUS-E2E）为未分派历史单
//   账龄(asOf=12-25, BIZ_DATE)：张三 66 / 李四 66 / 未分派 2318，合计 2450 两边一致
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const tableRows = () => page.locator('.el-table__body-wrapper tr')
const headers = async () => flat(await page.locator('.el-table__header-wrapper').first().innerText())

/** 打开某个 el-select 的可见下拉并点选项（坑 33：页面上会同时挂多个下拉） */
async function pickFromSelect(selectLocator, text) {
  await selectLocator.click()
  await page.waitForTimeout(350)
  const dd = page.locator('.el-select-dropdown')
  const n = await dd.count()
  for (let i = 0; i < n; i++) {
    const box = await dd.nth(i).boundingBox()
    if (!box || box.height < 10) continue
    const item = dd.nth(i).locator('.el-select-dropdown__item').filter({ hasText: text }).first()
    if (await item.count()) { await item.click(); return true }
  }
  return false
}

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 1. 客户档案：归属业务员
  await page.goto(BASE + '/base/customers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('客户列表有「归属业务员」列', (await headers()).includes('归属业务员'), (await headers()).slice(0, 300))
  const cusRows = tableRows()
  const cusCount = await cusRows.count()
  let liShown = false
  for (let i = 0; i < cusCount; i++) {
    const t = await cusRows.nth(i).innerText()
    if (t.includes('CUST-001') && t.includes('李四')) liShown = true
  }
  check('CUST-001 列表显示归属「李四」', liShown)
  // 新建抽屉里存在业务员下拉，且选项来自 /system/users/options
  await page.locator('.toolbar').getByRole('button', { name: '新建', exact: true }).click()
  await page.waitForTimeout(800)
  const dlg = page.locator('.el-dialog').filter({ hasText: '新建' }).last()
  check('新建客户弹窗有「归属业务员」', (await dlg.innerText()).includes('归属业务员'))
  const sel = dlg.locator('.el-select').first()
  const picked = await pickFromSelect(sel, '张三')
  check('业务员下拉能选到张三', picked)
  await page.screenshot({ path: 'e2e/m84-01-customer.png' })
  await dlg.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(400)

  // ---------------------------------------------- 2. 销售订单：签单人列 + 表单
  await page.goto(BASE + '/sales/orders', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  const oHeaders = await headers()
  check('订单列表有「签单人」列', oHeaders.includes('签单人'), oHeaders.slice(0, 300))
  const oRows = tableRows()
  const oCount = await oRows.count()
  let zhangOnOrder = false
  for (let i = 0; i < oCount; i++) {
    const t = await oRows.nth(i).innerText()
    if (t.includes('YS') === false && /张三/.test(t)) zhangOnOrder = true
    if (/张三/.test(t)) zhangOnOrder = true
  }
  check('订单列表出现签单人「张三」', zhangOnOrder)
  await page.getByRole('button', { name: /新建销售订单/ }).first().click()
  await page.waitForTimeout(900)
  // 订单表单是居中弹窗（不是右侧抽屉），按标题定位，避免抓到详情抽屉
  const orderDlg = page.locator('.el-dialog, .el-drawer').filter({ hasText: '新建销售订单' }).first()
  check('订单抽屉有「签单人」字段', (await orderDlg.innerText()).includes('签单人'))
  check('签单人占位提示跟随客户归属', (await orderDlg.innerText()).includes('留空 = 跟随客户归属'))
  await page.screenshot({ path: 'e2e/m84-02-order-form.png' })
  await orderDlg.locator('.el-dialog__headerbtn, .el-drawer__close-btn').first().click().catch(() => {})
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)

  // ---------------------------------------------- 3. 应收台账：业务员列
  await page.goto(BASE + '/finance/receivables', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  const rHeaders = await headers()
  check('应收台账有「业务员」列', rHeaders.includes('业务员'), rHeaders.slice(0, 300))
  const receiptText = await page.locator('.el-table__body-wrapper').first().innerText()
  check('应收行显示「张三」', receiptText.includes('张三'))
  check('应收行显示「李四」', receiptText.includes('李四'))
  check('未分派行显示「未分派」', receiptText.includes('未分派'))
  await page.screenshot({ path: 'e2e/m84-03-receivable.png' })

  // ---------------------------------------------- 4. 账龄分析：按业务员分组
  await page.goto(BASE + '/report/analysis', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const toolbar = page.locator('.toolbar').first()
  check('有「分组」切换', (await toolbar.innerText()).includes('分组'))
  const partnerOutstanding = flat(await page.locator('.metrics .el-card').first().locator('.value').innerText())
  const partnerCount = flat(await page.locator('.metrics .el-card').nth(2).locator('.value').innerText())
  await page.screenshot({ path: 'e2e/m84-04-aging-partner.png' })

  // 切「按业务员」
  await toolbar.getByText('按业务员', { exact: true }).click()
  await page.waitForTimeout(1800)
  const salesmanOutstanding = flat(await page.locator('.metrics .el-card').first().locator('.value').innerText())
  const salesmanCount = flat(await page.locator('.metrics .el-card').nth(2).locator('.value').innerText())
  check('切业务员后合计与按单位一致', partnerOutstanding === salesmanOutstanding,
    `${partnerOutstanding} vs ${salesmanOutstanding}`)
  check('第三张卡从「家」变成「人」', partnerCount.includes('家') && salesmanCount.includes('人'),
    `${partnerCount} / ${salesmanCount}`)
  const agingText = await page.locator('.el-table__body-wrapper').first().innerText()
  check('表格出现三个业务员行', ['张三', '李四', '未分派（历史单）'].every(t => agingText.includes(t)),
    agingText.slice(0, 300).replace(/\n/g, ' '))
  check('应付按钮在按业务员时禁用',
    await toolbar.locator('.el-radio-button', { hasText: '应付账龄' }).locator('input').isDisabled())
  check('口径说明写明「快照」', (await page.locator('.note').first().innerText()).includes('签单人快照'))
  await page.screenshot({ path: 'e2e/m84-05-aging-salesman.png' })

  // 切回去核对明细按钮仍在
  await toolbar.getByText('按往来单位', { exact: true }).click()
  await page.waitForTimeout(1600)
  check('切回按单位后仍有「明细」按钮',
    (await page.locator('.el-table__body-wrapper').first().innerText()).includes('明细'))
} catch (e) {
  errors.push('脚本异常: ' + e.message)
  await page.screenshot({ path: 'e2e/m84-99-error.png' })
} finally {
  await browser.close()
}

console.log('\n===== 汇总 =====')
console.log('PASS', pass, 'FAIL', fail)
if (errors.length) {
  console.log('错误：')
  errors.slice(0, 20).forEach(e => console.log('  -', e))
}
process.exit(fail || errors.length ? 1 : 0)
