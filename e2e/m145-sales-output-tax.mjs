// M145 浏览器回归：增值税二期（销售销项税 + 价税分离收口）
// 设计：yichen-erp/docs/vat-output-tax-design.md（D1~D14）
//
// 覆盖：销售订单新建弹窗：选物料后行税率自动带出 13%（价内税预览）→
//       填数量 100 / 单价 11.30 后金额下方出现「税 130」→ 合计条出现「含税 · 其中税额」→
//       税率改 6% 后税额按同一公式联动 63.96（不是写死 13%，坑 266 的反证口径）→
//       税率清空显示「按物料」（留空 = 下单时取物料默认，D2）→
//       订单详情抽屉：单价下方给 13%、金额下方给净额、右侧税额列、合计含税税额 →
//       出库详情抽屉：含税金额 / 其中税额 / 不含税金额三项 + 行「税 130」→
//       退货详情抽屉：退货金额下方「含税 · 其中销项税 39.00」+ 行税额列 →
//       毛利报表：卡片与列名都标「不含税」、口径说明写明 M145 收入改净额（D9）→
//       接口对账：订单行 / 出库行 / 退货行三处 net+tax=amount，毛利收入 = 净额
//
// 前置：后端 18080（含 M145，Flyway v109）、前端 5173 dev 在跑；
//       真机有物料 TAX-E2E-001（税率 13%）、订单 SO20270102-001（100×11.30）、
//       出库 SD20270102-001（100 件）、退货 XT20270102-001（退 30）。
// 本脚本不写库（只打开弹窗 / 抽屉，不提交）。
// 跑法：仓库根执行 node e2e/m145-sales-output-tax.mjs
import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m145'
const MATERIAL_CODE = 'TAX-E2E-001'
const ORDER_NO = 'SO20270102-001'
const DELIVERY_NO = 'SD20270102-001'
const RETURN_NO = 'XT20270102-001'

mkdirSync(SHOTS, { recursive: true })

let pass = 0
let fail = 0
const errors = []
const badApi = []
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const token = (() => {
  try {
    return readFileSync('/tmp/erp.token', 'utf8').trim()
  } catch {
    return ''
  }
})()

async function getJson(path) {
  const res = await fetch(API + path, { headers: { Authorization: `Bearer ${token}` } })
  return await res.json()
}

const num = (text) => Number(String(text || '').replace(/[^0-9.\-]/g, '')) || 0
const flat = (text) => String(text || '').replace(/\s+/g, ' ').trim()

/** 价内税：税额 = 金额 − 金额 / (1 + 税率)，与后端 TaxSplit 同口径（4 位舍入） */
const taxOf = (gross, rate) => {
  if (!rate || !gross) return 0
  const net = Math.round((gross / (1 + rate)) * 10000) / 10000
  return Math.round((gross - net) * 10000) / 10000
}

/** 点开 el-select 并挑可见下拉里的选项（坑 33：页面上会同时挂多个 popper） */
async function pickSelect(page, selectLocator, labelText) {
  await selectLocator.click()
  await page.waitForTimeout(800)
  const dds = page.locator('.el-select-dropdown')
  const n = await dds.count()
  for (let i = n - 1; i >= 0; i--) {
    const dd = dds.nth(i)
    const box = await dd.boundingBox()
    if (!box || box.height < 10) continue
    const item = dd.locator('.el-select-dropdown__item', { hasText: labelText }).first()
    if (await item.count()) {
      await item.click()
      return true
    }
  }
  return false
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const ctx = await browser.newContext({ viewport: { width: 1560, height: 1000 } })
const page = await ctx.newPage()

page.on('pageerror', (e) => {
  const detail = e && e.stack ? e.stack : String((e && e.message) || e)
  errors.push(`pageerror@${page.url()}: ${detail.slice(0, 400)}`)
})
page.on('console', (m) => { if (m.type() === 'error') errors.push('console.error: ' + m.text().slice(0, 200)) })

page.on('response', async (res) => {
  const url = res.url()
  if (!url.includes('/api/')) return
  if (res.status() >= 500) { badApi.push(`${res.status()} ${url}`); return }
  try {
    const body = await res.json()
    if (body && body.code && body.code !== 0) badApi.push(`${body.code} ${url} ${body.message}`)
  } catch { /* 非 JSON 忽略 */ }
})

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate((t) => localStorage.setItem('token', t), token)
  await page.evaluate(() => localStorage.setItem('realName', 'admin'))

  // ---------------------------------------------------------------- 1 销售订单新建弹窗：税率带出与税额联动
  await page.goto(BASE + '/sales/orders', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)
  await page.locator('button:has-text("新建销售订单")').first().click()
  await page.waitForTimeout(1600)

  const dialog = page.locator('.el-dialog').first()
  const dialogHeaders = await dialog.locator('.el-table__header-wrapper th').allInnerTexts()
  check('销售订单明细多了「税率」列', dialogHeaders.some((h) => flat(h) === '税率'), dialogHeaders.map(flat).join('|'))

  // 客户：端到端客户
  await pickSelect(page, dialog.locator('.el-select').first(), '端到端客户')
  await page.waitForTimeout(600)

  // 明细行选物料 → 税率自动带出物料默认 13%
  const itemRow = dialog.locator('.doc-items .el-table__body tbody tr').first()
  const materialSelect = itemRow.locator('.el-select').first()
  check('明细行选中验收物料', await pickSelect(page, materialSelect, MATERIAL_CODE), MATERIAL_CODE)
  await page.waitForTimeout(2200)

  // 按 td 定位（坑：一行里 el-select / el-date-picker 内部也有 input，不能按 input 序号取）
  // td 顺序 #0 / 物料1 / 数量2 / 单价3 / 交期4 / 税率5 / 金额6 / 来源7 / 操作8
  const cellInput = (i) => itemRow.locator('td').nth(i).locator('input').first()
  const qtyInput = cellInput(2)
  const priceInput = cellInput(3)
  const rateInput = cellInput(5)

  check('选物料后行税率自动带出 0.13', Math.abs(num(await rateInput.inputValue()) - 0.13) < 1e-9,
    await rateInput.inputValue())

  // 数量 100 / 单价 11.30
  await qtyInput.fill('100')
  await qtyInput.blur()
  await page.waitForTimeout(500)
  await priceInput.fill('11.30')
  await priceInput.blur()
  await page.waitForTimeout(900)

  let rowText = flat(await itemRow.innerText())
  check('金额下方出现「税 130.00」（1130 @ 13% 价内拆）',
    rowText.includes('税 130.00') && Math.abs(taxOf(1130, 0.13) - 130) < 0.005, rowText.slice(0, 200))

  let totalText = flat(await dialog.locator('.doc-total').first().innerText())
  check('合计条写明「含税 · 其中税额 ¥ 130.00」',
    totalText.includes('含税') && totalText.includes('其中税额') && totalText.includes('130.00'),
    totalText)

  // 反证（坑 266）：把税率改成 6%，税额必须跟着变 63.96 —— 写死的 13% 会在这里露馅
  await rateInput.fill('0.06')
  await rateInput.blur()
  await page.waitForTimeout(900)
  rowText = flat(await itemRow.innerText())
  totalText = flat(await dialog.locator('.doc-total').first().innerText())
  check('税率改 6% 后税额联动 63.96', rowText.includes('税 63.96') && totalText.includes('63.96'),
    rowText.slice(0, 160) + ' | ' + totalText)
  await page.screenshot({ path: `${SHOTS}/01-order-form-tax.png` })

  // 清空税率 → 显示「按物料」（留空 = 后端取物料默认）
  await rateInput.fill('')
  await rateInput.blur()
  await page.waitForTimeout(700)
  rowText = flat(await itemRow.innerText())
  check('税率清空显示「按物料」', rowText.includes('按物料'), rowText.slice(0, 160))
  await page.screenshot({ path: `${SHOTS}/02-order-form-rate-empty.png` })

  // 关掉弹窗（不提交）
  await dialog.locator('button:has-text("取消")').first().click()
  await page.waitForTimeout(800)

  // ---------------------------------------------------------------- 2 销售订单详情抽屉
  await page.locator('input[placeholder="搜索单据号..."]').first().fill(ORDER_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1800)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1800)

  const orderDrawer = page.locator('.el-drawer').first()
  const orderText = flat(await orderDrawer.innerText())
  check('订单详情：单价下方给「13%」', orderText.includes('13%'), orderText.slice(0, 260))
  check('订单详情：金额下方给「净 1,000.00」', orderText.includes('净 1,000.00'), orderText.slice(0, 300))
  check('订单详情：有独立「税额」列且为 130.00', orderText.includes('税额') && orderText.includes('130.00'),
    orderText.slice(0, 300))
  check('订单详情：合计写明含税与其中税额', orderText.includes('含税') && orderText.includes('其中税额'),
    orderText.slice(0, 200))
  await page.screenshot({ path: `${SHOTS}/03-order-detail-tax.png` })
  await page.locator('.el-drawer__close-btn').first().click()
  await page.waitForTimeout(900)

  // ---------------------------------------------------------------- 3 出库详情抽屉
  await page.goto(BASE + '/sales/deliveries', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2400)
  await page.locator('input[placeholder="搜索单据号..."]').first().fill(DELIVERY_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1600)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1800)

  const deliveryDrawer = page.locator('.el-drawer').first()
  const deliveryText = flat(await deliveryDrawer.innerText())
  check('出库详情：含税金额 1,130.00', deliveryText.includes('含税金额') && deliveryText.includes('1,130.00'),
    deliveryText.slice(0, 300))
  check('出库详情：其中税额 130.00', deliveryText.includes('其中税额') && deliveryText.includes('130.00'),
    deliveryText.slice(0, 300))
  check('出库详情：不含税金额 1,000.00', deliveryText.includes('不含税金额') && deliveryText.includes('1,000.00'),
    deliveryText.slice(0, 300))
  check('出库详情：行内单价下方给 13%、金额下方给「税 130.00」',
    deliveryText.includes('13%') && deliveryText.includes('税 130.00'), deliveryText.slice(0, 400))
  await page.screenshot({ path: `${SHOTS}/04-delivery-detail-tax.png` })
  await page.locator('.el-drawer__close-btn').first().click()
  await page.waitForTimeout(900)

  // ---------------------------------------------------------------- 4 退货详情抽屉
  await page.goto(BASE + '/sales/returns', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2400)
  await page.locator('input[placeholder="搜索退货单号..."]').first().fill(RETURN_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1600)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1800)

  const retDrawer = page.locator('.el-drawer').first()
  const retText = flat(await retDrawer.innerText())
  check('退货详情：退货金额下方「含税 · 其中销项税 39.00」',
    retText.includes('其中销项税') && retText.includes('39.00'), retText.slice(0, 300))
  check('退货详情：行内「净 300.00」+ 税额列 39.00',
    retText.includes('净 300.00') && retText.includes('39.00'), retText.slice(0, 320))
  await page.screenshot({ path: `${SHOTS}/05-return-detail-tax.png` })
  await page.locator('.el-drawer__close-btn').first().click()
  await page.waitForTimeout(900)

  // ---------------------------------------------------------------- 5 毛利报表：收入改净额
  await page.goto(BASE + '/report/sales-gross-margin', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(3000)
  const marginText = flat(await page.locator('.el-card').first().innerText())
  check('毛利页卡片标题写明「收入（不含税）」', marginText.includes('收入（不含税）'), marginText.slice(0, 200))
  check('毛利页口径说明写明 M145 收入改净额', marginText.includes('不含税') && marginText.includes('6001'),
    marginText.slice(0, 400))
  const marginHeaders = await page.locator('.el-table__header-wrapper th').allInnerTexts()
  check('毛利表列名「收入（不含税）」', marginHeaders.some((h) => flat(h).includes('收入（不含税）')),
    marginHeaders.map(flat).join('|'))
  await page.screenshot({ path: `${SHOTS}/06-margin-net-revenue.png` })

  // ---------------------------------------------------------------- 6 接口对账（页面只是搬运）
  const orderPage = await getJson(`/sales/orders?keyword=${ORDER_NO}&pageNum=1&pageSize=1`)
  const orderId = orderPage.data.records[0].id
  const orderDetail = await getJson(`/sales/orders/${orderId}`)
  const oi = orderDetail.data.items[0]
  check('接口：订单行 税率 0.13 / 净 1000 / 税 130 / 合计 1130',
    Math.abs(Number(oi.taxRate) - 0.13) < 1e-9
    && Math.abs(Number(oi.netAmount) - 1000) < 0.005
    && Math.abs(Number(oi.taxAmount) - 130) < 0.005
    && Math.abs(Number(oi.amount) - 1130) < 0.005,
    JSON.stringify({ taxRate: oi.taxRate, net: oi.netAmount, tax: oi.taxAmount, amount: oi.amount }))

  const deliveryPage = await getJson(`/sales/deliveries?keyword=${DELIVERY_NO}&pageNum=1&pageSize=1`)
  const deliveryId = deliveryPage.data.records[0].id
  const deliveryDetail = await getJson(`/sales/deliveries/${deliveryId}`)
  const di = deliveryDetail.data.items[0]
  check('接口：出库行 税率继承 0.13 / 净 1000 / 税 130（net+tax=amount）',
    Math.abs(Number(di.taxRate) - 0.13) < 1e-9
    && Math.abs(Number(di.netAmount) - 1000) < 0.005
    && Math.abs(Number(di.taxAmount) - 130) < 0.005
    && Math.abs(Number(di.netAmount) + Number(di.taxAmount) - Number(di.amount)) < 0.005,
    JSON.stringify({ taxRate: di.taxRate, net: di.netAmount, tax: di.taxAmount, amount: di.amount }))

  const retPage = await getJson(`/sales/returns?keyword=${RETURN_NO}&pageNum=1&pageSize=1`)
  const retId = retPage.data.records[0].id
  const retDetail = await getJson(`/sales/returns/${retId}`)
  const ri = retDetail.data.items[0]
  check('接口：退货行 税率 0.13 / 净 300 / 税 39（net+tax=amount）',
    Math.abs(Number(ri.taxRate) - 0.13) < 1e-9
    && Math.abs(Number(ri.netAmount) - 300) < 0.005
    && Math.abs(Number(ri.taxAmount) - 39) < 0.005
    && Math.abs(Number(ri.netAmount) + Number(ri.taxAmount) - Number(ri.amount)) < 0.005,
    JSON.stringify({ taxRate: ri.taxRate, net: ri.netAmount, tax: ri.taxAmount, amount: ri.amount }))

  const margin = await getJson(`/reports/sales-gross-margin?from=2027-01-02&to=2027-01-02&dimension=CUSTOMER`)
  const totalRevenue = Number(margin.data.totalRevenue || 0)
  check('接口：毛利收入 700（出库净 1000 − 退货净 300，不含税）', Math.abs(totalRevenue - 700) < 0.005,
    totalRevenue)
} catch (e) {
  check('脚本执行未抛异常', false, String(e && e.stack ? e.stack : e).slice(0, 400))
} finally {
  check('无 pageerror', errors.length === 0, errors.slice(0, 2).join(' ;; '))
  check('无接口 code≠0', badApi.length === 0, badApi.slice(0, 3).join(' ;; '))
  await browser.close()
}

console.log(`\nM145 浏览器回归：${pass} OK / ${fail} FAIL`)
process.exit(fail === 0 ? 0 : 1)
