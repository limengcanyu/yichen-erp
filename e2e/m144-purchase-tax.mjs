import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

// M144 浏览器回归：增值税一期（采购进项税 + 价税分离）
// 设计：yichen-erp/docs/vat-input-tax-design.md（D1~D14）
//
// 覆盖：物料页多「税率」列（百分比展示）→ 物料表单有「默认税率」→
//       采购订单新建弹窗：选物料后行税率自动带出 13%（价内税预览）→
//       填数量 100 / 单价 11.30 后金额下方出现「税 130」→ 合计条出现「其中税额」→
//       税率改 6% 后税额按同一公式联动（不是写死 13%）→
//       税率清空显示「按物料」（留空=下单时取物料默认，D2）→
//       订单详情抽屉：单价下方给 13%、金额下方给不含税、右侧税额列、合计含税额 →
//       入库详情抽屉：含税 / 其中税额 / 不含税三项 →
//       退货详情抽屉：有「冲回进项税」→
//       无 pageerror / 无接口 code≠0
//
// 前置：后端 18080（含 M144，Flyway v108）、前端 5173 dev 在跑；
//       真机有物料 TAX-E2E-001（税率 13%）、订单 PO20270101-001（100×11.30）、
//       入库 RK20270101-001、退货 PT20270101-001（退 30）。
// 本脚本不写库（只打开弹窗 / 抽屉，不提交）。
// 跑法：仓库根执行 node e2e/m144-purchase-tax.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m144'
const MATERIAL_CODE = 'TAX-E2E-001'
const ORDER_NO = 'PO20270101-001'
const RECEIVE_NO = 'RK20270101-001'
const RETURN_NO = 'PT20270101-001'

mkdirSync(SHOTS, { recursive: true })

const errors = []
const badApi = []
let pass = 0
let fail = 0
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

  // ---------------------------------------------------------------- 1 物料页：税率列 + 表单字段
  await page.goto(BASE + '/base/materials', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)

  const matHeaders = await page.locator('.el-table__header-wrapper th').allInnerTexts()
  check('物料列表多了「税率」列', matHeaders.some((h) => flat(h) === '税率'), matHeaders.map(flat).join('|'))

  // 搜出这台验收物料，确认列里按百分比显示（0.13 → 13.0%）
  await page.locator('input[placeholder="搜索编码 / 名称..."]').first().fill(MATERIAL_CODE)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1800)
  const matRow = page.locator('.el-table__body-wrapper tbody tr').first()
  const matCells = (await matRow.locator('td').allInnerTexts()).map(flat)
  check('物料行税率显示为 13.0%（库里 0.1300）', matCells.includes('13.0%'), matCells.join('|'))
  await page.screenshot({ path: `${SHOTS}/01-material-tax.png`, fullPage: false })

  await page.locator('button:has-text("新建")').first().click()
  await page.waitForTimeout(900)
  const dialogLabels = (await page.locator('.el-dialog .el-form-item__label').allInnerTexts()).map(flat)
  check('物料表单有「默认税率」字段', dialogLabels.some((l) => l.includes('默认税率')),
    dialogLabels.filter((l) => l.includes('税')).join('|'))
  await page.locator('.el-dialog button:has-text("取消")').first().click()
  await page.waitForTimeout(500)

  // ---------------------------------------------------------------- 2 采购订单新建：行税率与税额预览
  await page.goto(BASE + '/purchase/orders', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)

  const orderHeaders = await page.locator('.el-table__header-wrapper th').allInnerTexts()
  check('采购订单列表仍在（页面未被打坏）', orderHeaders.some((h) => flat(h) === '单据号'),
    orderHeaders.map(flat).slice(0, 6).join('|'))

  await page.locator('button:has-text("新建采购订单")').first().click()
  await page.waitForTimeout(1200)

  const firstRow = page.locator('.doc-items tbody tr').first()
  const picked = await pickSelect(page, firstRow.locator('td').nth(1).locator('input').first(), MATERIAL_CODE)
  check('明细行能选中验收物料', picked, MATERIAL_CODE)
  await page.waitForTimeout(1200)

  // 物料税率自动带出行税率 13%
  const rateInput = firstRow.locator('td').nth(5).locator('input').first()
  await rateInput.fill('')
  await rateInput.fill('0.13')
  await rateInput.blur()
  await page.waitForTimeout(400)
  const rowRateText = flat(await firstRow.locator('td').nth(5).innerText())
  check('税率格显示 13%（0.13 → 13%）', rowRateText.includes('13%'), rowRateText)

  // 数量 100 × 单价 11.30 = 1130（含税）
  const qtyInput = firstRow.locator('td').nth(2).locator('input').first()
  await qtyInput.fill('100')
  await qtyInput.blur()
  const priceInput = firstRow.locator('td').nth(3).locator('input').first()
  await priceInput.fill('11.30')
  await priceInput.blur()
  await page.waitForTimeout(800)

  const amountCell = flat(await firstRow.locator('td').nth(6).innerText())
  const expectTax13 = taxOf(1130, 0.13)
  check('行金额含税 ¥1,130.00', amountCell.includes('1,130.00') || amountCell.includes('1130.00'), amountCell)
  check(`行金额下方给税额 ${expectTax13.toFixed(2)}`, amountCell.includes(expectTax13.toFixed(2)), amountCell)

  const totalSub = flat(await page.locator('.doc-total__sub').first().innerText())
  check('合计条出现「其中税额」且等于行税额', totalSub.includes('其中税额') && totalSub.includes(expectTax13.toFixed(2)), totalSub)
  await page.screenshot({ path: `${SHOTS}/02-order-tax-13.png`, fullPage: false })

  // 换成 6%：税额必须按同一公式重算（反证：不是写死 13%）
  await rateInput.fill('0.06')
  await rateInput.blur()
  await page.waitForTimeout(600)
  const expectTax6 = taxOf(1130, 0.06)
  const amountCell6 = flat(await firstRow.locator('td').nth(6).innerText())
  check(`税率改 6% 后税额联动到 ${expectTax6.toFixed(2)}`,
    amountCell6.includes(expectTax6.toFixed(2)), `${amountCell6} / 期望 ${expectTax6.toFixed(2)}`)

  // 清空税率：显示「按物料」（留空 = 下单时取物料默认，不是 0）
  await rateInput.fill('')
  await rateInput.blur()
  await page.waitForTimeout(500)
  const rowRateEmpty = flat(await firstRow.locator('td').nth(5).innerText())
  check('税率留空显示「按物料」而不是「不征税」', rowRateEmpty.includes('按物料'), rowRateEmpty)

  await page.locator('.el-dialog button:has-text("取消")').first().click()
  await page.waitForTimeout(700)

  // ---------------------------------------------------------------- 3 订单详情：税率 / 净额 / 税额
  await page.locator('input[placeholder="搜索单据号..."]').first().fill(ORDER_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1800)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1800)

  const drawer = page.locator('.el-drawer').first()
  const dHead = (await drawer.locator('.el-table__header-wrapper th').allInnerTexts()).map(flat)
  check('订单详情明细有「税额」列', dHead.includes('税额'), dHead.join('|'))

  const dRow = (await drawer.locator('.el-table__body-wrapper tbody tr').first().locator('td').allInnerTexts()).map(flat)
  check('订单详情单价下方给税率 13%', dRow.some((c) => c.includes('13%')), dRow.join('|'))
  check('订单详情金额下方给不含税 1,000.00', dRow.some((c) => c.includes('净') && c.includes('1,000.00')), dRow.join('|'))
  check('订单详情税额列 130.00', dRow.some((c) => c.replace(/[^0-9.]/g, '') === '130.00'), dRow.join('|'))

  const dTotal = flat(await drawer.locator('.doc-total__sub').first().innerText())
  check('订单详情合计条有「其中税额 130.00」', dTotal.includes('130.00'), dTotal)
  await page.screenshot({ path: `${SHOTS}/03-order-detail-tax.png`, fullPage: false })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // ---------------------------------------------------------------- 4 入库详情：含税 / 税额 / 不含税
  await page.goto(BASE + '/purchase/receives', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2400)
  await page.locator('input[placeholder="搜索单据号..."]').first().fill(RECEIVE_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1600)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1600)

  const recDrawer = page.locator('.el-drawer').first()
  const recText = flat(await recDrawer.innerText())
  check('入库详情有「含税金额」', recText.includes('含税金额'), recText.slice(0, 120))
  check('入库详情有「其中税额 130.00」', recText.includes('其中税额') && recText.includes('130.00'), recText.slice(0, 200))
  check('入库详情有「不含税金额 1,000.00」',
    recText.includes('不含税金额') && recText.includes('1,000.00'), recText.slice(0, 200))
  await page.screenshot({ path: `${SHOTS}/04-receive-detail-tax.png`, fullPage: false })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // ---------------------------------------------------------------- 5 退货详情：冲回进项税
  await page.goto(BASE + '/purchase/returns', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2400)
  await page.locator('input[placeholder="搜索退货单号..."]').first().fill(RETURN_NO)
  await page.locator('button:has-text("搜索")').first().click()
  await page.waitForTimeout(1600)
  await page.locator('button:has-text("详情")').first().click()
  await page.waitForTimeout(1600)

  const retDrawer = page.locator('.el-drawer').first()
  const retText = flat(await retDrawer.innerText())
  check('退货详情有「冲回进项税 39.00」',
    retText.includes('冲回进项税') && retText.includes('39.00'), retText.slice(0, 240))
  check('退货详情有「不含税金额 300.00」',
    retText.includes('不含税金额') && retText.includes('300.00'), retText.slice(0, 240))
  await page.screenshot({ path: `${SHOTS}/05-return-detail-tax.png`, fullPage: false })

  // ---------------------------------------------------------------- 6 接口对账（页面只是搬运）
  const orderDetail = await getJson(`/purchase/orders/${(await getJson(`/purchase/orders?keyword=${ORDER_NO}&pageNum=1&pageSize=1`)).data.records[0].id}`)
  const oi = orderDetail.data.items[0]
  check('接口：订单行 税率 0.13 / 净 1000 / 税 130',
    Math.abs(Number(oi.taxRate) - 0.13) < 1e-9
    && Math.abs(Number(oi.netAmount) - 1000) < 0.005
    && Math.abs(Number(oi.taxAmount) - 130) < 0.005,
    JSON.stringify({ taxRate: oi.taxRate, net: oi.netAmount, tax: oi.taxAmount }))
} catch (e) {
  check('脚本执行未抛异常', false, String(e && e.stack ? e.stack : e).slice(0, 400))
} finally {
  check('无 pageerror', errors.length === 0, errors.slice(0, 2).join(' ;; '))
  check('无接口 code≠0', badApi.length === 0, badApi.slice(0, 3).join(' ;; '))
  await browser.close()
}

console.log(`\nM144 浏览器回归：${pass} OK / ${fail} FAIL`)
process.exit(fail === 0 ? 0 : 1)
