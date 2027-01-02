// M146 浏览器回归：价税模式（单据级「含税 / 不含税」录入口径）
// 设计：yichen-erp/docs/tax-mode-design.md（D1~D12，判据 1~8）
//
// 覆盖：销售订单新建弹窗：默认「含税」→ 100×11.30@13% 金额 1,130.00 / 税 130.00 →
//       切「不含税」单价换算成 10.0000、金额仍 1,130.00（判据 7：切换不改金额）→
//       合计条改文案「不含税 ¥ 1,000.00 + 税额 ¥ 130.00」→ 单价列表头变「单价(不含税)」→
//       切回「含税」单价回到 11.3000、金额仍 1,130.00（R4 的反证口径）→
//       价外订单详情抽屉：单价(不含税) + 净 1,000.00 + 税额 130.00 →
//       价外出库详情：口径标签「单价不含税」→ 价内退货详情：标签必须仍为「单价含税」→
//       采购订单弹窗同样有切换器且切后换算单价 →
//       接口对账：价外单 net + tax = amount、taxMode 落库 EXCLUSIVE
//
// 前置：后端 18080（含 M146，Flyway v110）、前端 5173 dev 在跑；
//       真机有物料 TAX-E2E-001（13%）、价外单 SO20270102-002（100×10.00 净价）、
//       其出库 SD20270102-002（已审核）、价内退货 XT20270102-001。
// 本脚本不写库（只开弹窗 / 抽屉，不保存）。
// 跑法：仓库根执行 node e2e/m146-tax-mode.mjs
import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m146'
const MATERIAL_CODE = 'TAX-E2E-001'
const ORDER_NO = 'SO20270102-002' // 价外（净价 10.00）
const DELIVERY_NO = 'SD20270102-002' // 价外单的出库
const RETURN_NO = 'XT20270102-001' // 价内退货（历史口径，不许被标成不含税）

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
const round4 = (v) => Math.round(v * 10000) / 10000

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

/** 明细行的金额文本（td 索引按各页列序给） */
async function cellText(row, index) {
  return flat(await row.locator('td').nth(index).innerText())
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

  // ---------------------------------------------------------------- 1 销售订单：口径切换与单价换算
  await page.goto(BASE + '/sales/orders', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)
  await page.locator('button:has-text("新建销售订单")').first().click()
  await page.waitForTimeout(1600)

  const dialog = page.locator('.el-dialog').first()
  const dialogText = flat(await dialog.innerText())
  check('弹窗有「金额口径」切换器（含税 / 不含税）',
    dialogText.includes('含税') && dialogText.includes('不含税'), dialogText.slice(0, 160))

  const inclusiveRadio = dialog.locator('.mode-switch .el-radio-button', { hasText: '含税' }).first()
  const exclusiveRadio = dialog.locator('.mode-switch .el-radio-button', { hasText: '不含税' }).first()
  check('默认口径是「含税」',
    (await inclusiveRadio.getAttribute('class') || '').includes('is-active'),
    await inclusiveRadio.getAttribute('class'))

  // 客户 + 物料
  await pickSelect(page, dialog.locator('.el-select').first(), '端到端客户')
  await page.waitForTimeout(600)
  const itemRow = dialog.locator('.doc-items .el-table__body tbody tr').first()
  check('明细行选中验收物料', await pickSelect(page, itemRow.locator('.el-select').first(), MATERIAL_CODE), MATERIAL_CODE)
  await page.waitForTimeout(2200)

  // td 顺序 #0 / 物料1 / 数量2 / 单价3 / 交期4 / 税率5 / 金额6 / 来源7 / 操作8
  const cellInput = (i) => itemRow.locator('td').nth(i).locator('input').first()
  const qtyInput = cellInput(2)
  const priceInput = cellInput(3)
  const rateInput = cellInput(5)

  await qtyInput.fill('100')
  await qtyInput.blur()
  await page.waitForTimeout(400)
  await priceInput.fill('11.30')
  await priceInput.blur()
  await page.waitForTimeout(900)

  check('价内：单价 11.30 原样', Math.abs(num(await priceInput.inputValue()) - 11.3) < 1e-9,
    await priceInput.inputValue())
  let amountCell = await cellText(itemRow, 6)
  check('价内：金额 1,130.00 + 税 130.00', amountCell.includes('1,130.00') && amountCell.includes('130.00'),
    amountCell)
  let totalText = flat(await dialog.locator('.doc-total').first().innerText())
  check('价内合计条：含税 · 其中税额 ¥ 130.00',
    totalText.includes('含税') && totalText.includes('130.00'), totalText)

  // 切到不含税：单价换算成 10.0000，金额不变（判据 7 + R4 的反证点）
  await exclusiveRadio.click()
  await page.waitForTimeout(1000)
  const priceAfterSwap = num(await priceInput.inputValue())
  check('切不含税：单价换算成 10.0000', Math.abs(priceAfterSwap - 10) < 1e-6, String(priceAfterSwap))
  amountCell = await cellText(itemRow, 6)
  check('切不含税：金额仍 1,130.00（切换不改金额）', amountCell.includes('1,130.00') && amountCell.includes('130.00'),
    amountCell)
  totalText = flat(await dialog.locator('.doc-total').first().innerText())
  check('价外合计条：不含税 1,000.00 + 税额 130.00',
    totalText.includes('1,000.00') && totalText.includes('130.00') && totalText.includes('不含税'), totalText)
  const headers = (await dialog.locator('.doc-items .el-table__header-wrapper th').allInnerTexts()).map(flat)
  check('价外：单价列表头变「单价(不含税)」',
    headers.some((h) => h.includes('单价') && h.includes('不含税')), headers.join('|'))
  check('价外：提示「单价为不含税价」', flat(await dialog.innerText()).includes('单价为不含税价'),
    flat(await dialog.innerText()).slice(0, 120))
  await page.screenshot({ path: `${SHOTS}/01-order-form-exclusive.png` })

  // 切回含税：单价回到 11.3000、金额仍 1,130.00（只改解释不换算单价会在这里露馅）
  await inclusiveRadio.click()
  await page.waitForTimeout(1000)
  const priceBack = num(await priceInput.inputValue())
  check('切回含税：单价回到 11.3000', Math.abs(priceBack - 11.3) < 1e-6, String(priceBack))
  amountCell = await cellText(itemRow, 6)
  check('切回含税：金额仍 1,130.00', amountCell.includes('1,130.00'), amountCell)
  await page.screenshot({ path: `${SHOTS}/02-order-form-inclusive.png` })

  // 关掉弹窗（不提交）
  await dialog.locator('button:has-text("取消")').first().click()
  await page.waitForTimeout(900)

  // ---------------------------------------------------------------- 2 价外订单详情抽屉
  await page.locator('input[placeholder="搜索单据号..."]').first().fill(ORDER_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1800)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1800)

  const orderDrawer = page.locator('.el-drawer').first()
  const orderText = flat(await orderDrawer.innerText())
  check('价外订单详情：单价(不含税) 表头', orderText.includes('单价(不含税)'), orderText.slice(0, 260))
  check('价外订单详情：净 1,000.00 + 税额 130.00',
    orderText.includes('净 1,000.00') && orderText.includes('130.00'), orderText.slice(0, 320))
  check('价外订单详情：合计条给不含税 1,000.00',
    orderText.includes('不含税') && orderText.includes('1,000.00'), orderText.slice(-220))
  await page.screenshot({ path: `${SHOTS}/03-order-detail-exclusive.png` })
  await orderDrawer.locator('.el-drawer__close-btn').first().click().catch(() => {})
  await page.waitForTimeout(800)

  // ---------------------------------------------------------------- 3 出库详情：口径标签
  await page.goto(BASE + '/sales/deliveries', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2400)
  await page.locator('input[placeholder="搜索单据号..."]').first().fill(DELIVERY_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1600)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1600)
  const drawDrawer = page.locator('.el-drawer').first()
  const drawText = flat(await drawDrawer.innerText())
  check('价外出库详情：口径标签「单价不含税」', drawText.includes('单价不含税'), drawText.slice(0, 240))
  check('价外出库详情：金额 1,130.00 与税额 130.00',
    drawText.includes('1,130.00') && drawText.includes('130.00'), drawText.slice(0, 300))
  await page.screenshot({ path: `${SHOTS}/04-delivery-detail-exclusive.png` })
  await drawDrawer.locator('.el-drawer__close-btn').first().click().catch(() => {})
  await page.waitForTimeout(800)

  // ---------------------------------------------------------------- 4 价内退货详情：标签仍是含税（不许被误标）
  await page.goto(BASE + '/sales/returns', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2400)
  await page.locator('input[placeholder="搜索退货单号..."]').first().fill(RETURN_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1600)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1600)
  const retDrawer = page.locator('.el-drawer').first()
  const retText = flat(await retDrawer.innerText())
  check('价内退货详情：标签「单价含税」', retText.includes('单价含税') && !retText.includes('单价不含税'),
    retText.slice(0, 240))
  await page.screenshot({ path: `${SHOTS}/05-return-detail-inclusive.png` })
  await retDrawer.locator('.el-drawer__close-btn').first().click().catch(() => {})
  await page.waitForTimeout(800)

  // ---------------------------------------------------------------- 5 采购订单：同一套切换器
  await page.goto(BASE + '/purchase/orders', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2400)
  await page.locator('button:has-text("新建采购订单")').first().click()
  await page.waitForTimeout(1600)
  const pdialog = page.locator('.el-dialog').first()
  const pdialogText = flat(await pdialog.innerText())
  check('采购弹窗也有「金额口径」切换器',
    pdialogText.includes('含税') && pdialogText.includes('不含税'), pdialogText.slice(0, 160))

  await pickSelect(page, pdialog.locator('.el-select').first(), '端到端供应商')
  await page.waitForTimeout(600)
  const pRow = pdialog.locator('.doc-items .el-table__body tbody tr').first()
  check('采购明细行选中验收物料', await pickSelect(page, pRow.locator('.el-select').first(), MATERIAL_CODE),
    MATERIAL_CODE)
  await page.waitForTimeout(2200)

  // td 顺序 #0 / 物料1 / 数量2 / 单价3 / 交期4 / 税率5 / 金额6 / 操作7
  const pQty = pRow.locator('td').nth(2).locator('input').first()
  const pPrice = pRow.locator('td').nth(3).locator('input').first()
  await pQty.fill('100')
  await pQty.blur()
  await page.waitForTimeout(400)
  await pPrice.fill('11.30')
  await pPrice.blur()
  await page.waitForTimeout(800)
  let pAmount = await cellText(pRow, 6)
  check('采购价内：金额 1,130.00', pAmount.includes('1,130.00'), pAmount)

  await pdialog.locator('.mode-switch .el-radio-button', { hasText: '不含税' }).first().click()
  await page.waitForTimeout(900)
  check('采购切不含税：单价换算成 10.0000', Math.abs(num(await pPrice.inputValue()) - 10) < 1e-6,
    await pPrice.inputValue())
  pAmount = await cellText(pRow, 6)
  check('采购切不含税：金额仍 1,130.00', pAmount.includes('1,130.00'), pAmount)
  await page.screenshot({ path: `${SHOTS}/06-purchase-form-exclusive.png` })
  await pdialog.locator('button:has-text("取消")').first().click()
  await page.waitForTimeout(700)

  // ---------------------------------------------------------------- 6 接口对账
  const list = await getJson(`/sales/orders?pageNum=1&pageSize=20&keyword=${ORDER_NO}`)
  const head = (list.data.records || [])[0] || {}
  check('接口：价外单头 taxMode=EXCLUSIVE', head.taxMode === 'EXCLUSIVE', String(head.taxMode))
  const detail = await getJson(`/sales/orders/${head.id}`)
  const line = (detail.data.items || [])[0] || {}
  const net = Number(line.netAmount)
  const tax = Number(line.taxAmount)
  const amount = Number(line.amount)
  check('接口：价外行 net + tax = amount', Math.abs(round4(net + tax) - amount) < 1e-6,
    `${net} + ${tax} = ${amount}`)
  check('接口：价外行 net = 数量 × 净单价（1000 = 100 × 10）',
    Math.abs(net - Number(line.quantity) * Number(line.price)) < 1e-6,
    `${line.quantity} × ${line.price} = ${net}`)
  check('接口：价外行 tax = net × 13%', Math.abs(round4(net * 0.13) - tax) < 1e-6, `${net} × 0.13 = ${tax}`)
} catch (e) {
  check('脚本执行未抛异常', false, String((e && e.stack) || e).slice(0, 400))
} finally {
  await browser.close()
}

console.log(`\n=== M146 浏览器回归：${pass} OK / ${fail} FAIL ===`)
if (errors.length) {
  console.log('--- 页面报错 ---')
  errors.slice(0, 10).forEach((e) => console.log('  ' + e))
}
if (badApi.length) {
  console.log('--- 接口异常 ---')
  badApi.slice(0, 10).forEach((b) => console.log('  ' + b))
}
process.exit(fail === 0 && errors.length === 0 && badApi.length === 0 ? 0 : 1)
