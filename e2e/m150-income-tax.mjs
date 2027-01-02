// M150 浏览器回归：企业所得税季度预缴（计提借 6801 / 贷 2221-07，缴纳并入税款缴纳第五项）
// 设计：yichen-erp/docs/income-tax-design.md（D1~D10、判据 1~8）
//
// 覆盖：侧栏有「企业所得税」入口（坑 49：路由 + 权限 + 手写菜单三处）→
//       接口基线：2027-01 利润总额 1971.92 × 25% = 应纳 492.98，本年已预缴 492.98 → 本次 0（skipped）→
//       五张卡（利润 / 应纳 / 已预缴 / 本次 / 2221-07 余额）与接口逐分一致 →
//       算式行「本次 = 应纳 − 已预缴」+ 预缴基准日 →「本次无需预缴」提示（D4 累计口径）→
//       工具条「2027Q1 已预缴」+「已预缴 IT20270102-002」→ 计提按钮置灰（同季已有有效单，D4）→
//       预缴台账（M150 修「存储季末月 / 展示申报月」归一化）：季初月 2027-01 也能查到 2027-03 的两张单 →
//       有效行 IT20270102-002（25% / 492.98 / 凭证 PZ20270102-020 / 已预缴）→
//       已作废行 IT20270102-001（已作废 + 作废日期可见，坑 63）→
//       口径说明七条 → 税率改 5%：年累计应纳变 98.60（快照随单可切，D5）→
//       切到 2027-04（Q2）：按累计口径本次仍是 0、台账空态「还没有做过所得税预缴」→
//       税款缴纳页第五项：第六张卡「应交企业所得税（2221-07）」+ 缴款行「所得税」输入 + 台账「所得税」列（M150 D7）→
//       无 pageerror / 无 code≠0 接口
//
// 前置：后端 18080（含 M150、Flyway v113）、前端 5173 dev 在跑；真机 2027-01 已走完
//       「计提 IT001 → 缴纳 TF003 → 作废缴纳 → 作废预缴 IT001 → 重新计提 IT002 → 缴纳 TF004」，
//       当前为「2027Q1 已预缴 + 已缴清」态（2221-07 余额 0）。
//       本脚本只读，不写库（写链路已在真机验收用 curl 走完）。
// 跑法：仓库根执行 node e2e/m150-income-tax.mjs
import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m150'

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

const flat = (text) => String(text || '').replace(/\s+/g, ' ').trim()
const num = (text) => Number(String(text || '').replace(/,/g, '').replace(/[^0-9.\-]/g, '')) || 0
const round4 = (v) => Math.round(Number(v || 0) * 10000) / 10000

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

async function metricCards() {
  return await page.$$eval('.metric-card', (els) => els.map((e) => ({
    label: (e.querySelector('.label')?.textContent || '').trim(),
    value: (e.querySelector('.value')?.textContent || '').trim()
  })))
}
const cardOf = (cards, label) => cards.find((c) => c.label === label)

// 坑 33：Element Plus 下拉渲染到 body，页面上会同时挂多个 popper，必须挑可见的那个
async function pickVisibleOption(selectLocator, text) {
  await selectLocator.click()
  await page.waitForTimeout(450)
  const items = page.locator('.el-select-dropdown__item')
  const n = await items.count()
  for (let i = 0; i < n; i++) {
    const it = items.nth(i)
    const visible = await it.evaluate((el) => el.getBoundingClientRect().height > 0)
    if (!visible) continue
    if (flat(await it.innerText()).includes(text)) {
      await it.click()
      return true
    }
  }
  return false
}

async function pickMonth(value) {
  const picker = page.locator('.toolbar .el-date-editor input').first()
  await picker.click()
  await page.waitForTimeout(500)
  await picker.evaluate((el) => el.removeAttribute('readonly'))
  await picker.fill(value)
  await picker.press('Enter')
  await page.waitForTimeout(2600)
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate((t) => localStorage.setItem('token', t), token)
  await page.evaluate(() => localStorage.setItem('realName', 'admin'))

  // ---------------------------------------------------------------- 0 侧栏入口（坑 49）
  await page.goto(BASE + '/finance/income-tax', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(3000)
  const sideText = flat(await page.locator('.side-menu').first().innerText())
  check('侧栏有「企业所得税」入口（手写菜单数组已同步）', sideText.includes('企业所得税'), sideText.slice(-200))

  // ---------------------------------------------------------------- 1 接口基线
  const pvRes = await getJson('/finance/income-tax/preview?period=2027-01')
  check('接口 /finance/income-tax/preview?period=2027-01 返回 code=0',
    pvRes.code === 0, JSON.stringify(pvRes).slice(0, 160))
  const pv = pvRes.data || {}
  check('预览规范化：period 2027-03 / quarter 2027Q1（入参是季初月 2027-01，D2）',
    pv.period === '2027-03' && pv.quarter === '2027Q1', `${pv.period} / ${pv.quarter}`)
  check('预览算式：利润 1971.92 × 25% = 应纳 492.98（D1 取利润表本年累计 / D3 max(0)×税率）',
    round4(pv.yearProfit) === 1971.92 && round4(pv.taxRate) === 0.25 && round4(pv.taxAmount) === 492.98,
    `${pv.yearProfit} × ${pv.taxRate} = ${pv.taxAmount}`)
  check('累计口径：已预缴 492.98 → 本次 0 且 skipped（D4，第二季不重复计第一季利润）',
    round4(pv.provisionedBefore) === 492.98 && round4(pv.currentAmount) === 0 && pv.skipped === true,
    `已预缴 ${pv.provisionedBefore} / 本次 ${pv.currentAmount} / skipped ${pv.skipped}`)
  check('2221-07 余额 0（已缴纳缴清）+ 同季已有有效单 IT20270102-002',
    round4(pv.payableBalance) === 0 && pv.existingDocNo === 'IT20270102-002' && pv.periodClosed === false,
    `余额 ${pv.payableBalance} / 有效单 ${pv.existingDocNo}`)

  const listRes = await getJson('/finance/income-tax?period=2027-01&pageNum=1&pageSize=20')
  const rows = listRes.data?.records || []
  check('台账按申报月查（季初月 2027-01 → 季末月 2027-03 两张单，坑 58 同族已修）',
    Number(listRes.data?.total) === 2 && rows.length === 2,
    `total=${listRes.data?.total} ${rows.map((r) => r.docNo).join(',')}`)
  const posted = rows.find((r) => r.status === 'POSTED')
  const reversed = rows.find((r) => r.status === 'REVERSED')
  check('台账两态齐：一张有效 + 一张已作废（坑 63 作废日期单独存列）',
    !!posted && !!reversed && !!reversed.reversedDate,
    rows.map((r) => `${r.docNo}:${r.status}:${r.reversedDate || '-'}`).join(','))

  // ---------------------------------------------------------------- 2 五张卡 + 算式行
  const cards = await metricCards()
  check('五张指标卡齐（利润 / 应纳 / 已预缴 / 本次 / 2221-07 余额）',
    cards.length === 5 && !!cardOf(cards, '本年累计利润总额') && !!cardOf(cards, '应交所得税余额（2221-07）'),
    cards.map((c) => c.label).join('|'))
  check('本年累计利润总额卡 = 1,971.92', Math.abs(num(cardOf(cards, '本年累计利润总额')?.value) - 1971.92) < 0.005,
    cardOf(cards, '本年累计利润总额')?.value)
  check('年累计应纳税额卡 = 492.98', Math.abs(num(cardOf(cards, '年累计应纳税额')?.value) - 492.98) < 0.005,
    cardOf(cards, '年累计应纳税额')?.value)
  check('本年已预缴卡 = 492.98', Math.abs(num(cardOf(cards, '本年已预缴')?.value) - 492.98) < 0.005,
    cardOf(cards, '本年已预缴')?.value)
  check('本次应预缴卡 = 0.00（累计口径已缴足）', Math.abs(num(cardOf(cards, '本次应预缴')?.value)) < 0.005,
    cardOf(cards, '本次应预缴')?.value)
  check('2221-07 余额卡 = 0.00（已由税款缴纳第五项缴清）',
    Math.abs(num(cardOf(cards, '应交所得税余额（2221-07）')?.value)) < 0.005,
    cardOf(cards, '应交所得税余额（2221-07）')?.value)
  check('应纳卡副标写「max(0, 利润) × 税率 25%」（税率按百分比显示，不是 0.25）',
    flat(await page.locator('.metric-card').nth(1).innerText()).includes('税率 25%'),
    flat(await page.locator('.metric-card').nth(1).innerText()))

  const formula = flat(await page.locator('.formula').first().innerText())
  check('算式行：本次 = 应纳 492.98 − 已预缴 492.98 = 0.00 + 预缴基准日 2027-01-02',
    formula.includes('492.98') && formula.includes('0.00') && formula.includes('2027-01-02'), formula)

  const alertText = flat(await page.locator('.el-alert').first().innerText())
  check('提示条「本次无需预缴」且说明已预缴（不是报错红条）',
    alertText.includes('无需预缴') || alertText.includes('已预缴'), alertText)

  // ---------------------------------------------------------------- 3 工具条与按钮态
  const toolbar = flat(await page.locator('.toolbar').first().innerText())
  check('工具条标「2027Q1 已预缴」+「已预缴 IT20270102-002」',
    toolbar.includes('2027Q1') && toolbar.includes('已预缴') && toolbar.includes('IT20270102-002'), toolbar)
  check('计提预缴按钮置灰（同季已有有效单，D4 期间唯一）',
    (await page.getByRole('button', { name: /计提预缴/ }).first().isDisabled()) === true)
  await page.screenshot({ path: `${SHOTS}/01-income-tax-2027-01.png`, fullPage: true })

  // ---------------------------------------------------------------- 4 预缴台账
  const table = page.locator('.el-table').first()
  const trRows = (await table.locator('.el-table__body tbody tr').allInnerTexts()).map(flat)
  check('预缴台账两行（有效 + 已作废）', trRows.length === 2, trRows.join(' || '))
  check('有效行：IT20270102-002 + 2027Q1 + 2027-01-02 + 1,971.92 + 25% + 492.98 + 凭证 + 已预缴',
    trRows.some((t) => t.includes(posted?.docNo || '#') && t.includes('2027Q1') && t.includes('2027-01-02')
      && t.includes('1,971.92') && t.includes('25%') && t.includes('492.98')
      && t.includes(posted?.voucherNo || '#') && t.includes('已预缴')),
    trRows.join(' || '))
  check('已作废行：IT20270102-001 + 状态「已作废」+ 作废日期 2027-01-02 + 原凭证仍可见（坑 63）',
    trRows.some((t) => t.includes(reversed?.docNo || '#') && t.includes('已作废')
      && t.includes(reversed?.reversedDate || '#') && t.includes(reversed?.voucherNo || '#')),
    trRows.join(' || '))
  check('接口已作废单带红冲凭证号（列表只展示作废日期，红冲凭证在接口里，坑 63）',
    !!reversed?.reversedVoucherNo && !!reversed?.reversedVoucherId,
    `${reversed?.reversedVoucherNo || '-'} / ${reversed?.reversedVoucherId || '-'}`)
  const headerText = flat(await table.locator('.el-table__header').first().innerText())
  check('列头齐（单号 / 季度 / 预缴日 / 本年累计利润 / 税率 / 年累计应纳 / 本次预缴 / 凭证号 / 状态）',
    ['单号', '季度', '预缴日', '本年累计利润', '税率', '年累计应纳', '本次预缴', '凭证号', '状态']
      .every((h) => headerText.includes(h)),
    headerText)

  // ---------------------------------------------------------------- 5 口径说明
  const notes = flat(await page.locator('.notes').first().innerText())
  check('口径说明七条齐（基数 / 按季累计 / 亏损 / 税率快照 / 6801 / 缴纳在别页 / 关账检查）',
    notes.includes('基数') && notes.includes('按季累计') && notes.includes('亏损')
      && notes.includes('税率随单快照') && notes.includes('6801') && notes.includes('「税款缴纳」')
      && notes.includes('关账检查'), notes.slice(0, 300))

  // ---------------------------------------------------------------- 6 税率切 5%（D5 快照随单可切）
  const okRate = await pickVisibleOption(page.locator('.toolbar .el-select').first(), '小微 5%')
  await page.waitForTimeout(2200)
  const afterRate = await metricCards()
  check('税率选「小微 5%」后年累计应纳 = 98.60（1971.92 × 5%，D5 不建配置表、随单快照）',
    okRate && Math.abs(num(cardOf(afterRate, '年累计应纳税额')?.value) - 98.6) < 0.005,
    cardOf(afterRate, '年累计应纳税额')?.value)
  check('本次仍 0（已预缴 492.98 ≥ 应纳 98.60，累计口径不倒退）',
    Math.abs(num(cardOf(afterRate, '本次应预缴')?.value)) < 0.005,
    cardOf(afterRate, '本次应预缴')?.value)
  await page.screenshot({ path: `${SHOTS}/02-rate-5pct.png`, fullPage: true })
  // 切回「沿用上一张单的税率」，恢复真机默认口径
  await pickVisibleOption(page.locator('.toolbar .el-select').first(), '沿用上一张单的税率')
  await page.waitForTimeout(2200)

  // ---------------------------------------------------------------- 7 切到 Q2（2027-04）：累计口径仍 0、台账空
  await pickMonth('2027-04')
  const q2Toolbar = flat(await page.locator('.toolbar').first().innerText())
  if (q2Toolbar.includes('2027-04') || q2Toolbar.includes('2027Q2')) {
    check('切到 2027-04：季度显示 2027Q2', q2Toolbar.includes('2027Q2'), q2Toolbar)
    const q2Cards = await metricCards()
    check('切到 2027-04：已预缴 492.98 仍是本年累计、本次 0（D4 第二季不重复计）',
      Math.abs(num(cardOf(q2Cards, '本年已预缴')?.value) - 492.98) < 0.005
        && Math.abs(num(cardOf(q2Cards, '本次应预缴')?.value)) < 0.005,
      `${cardOf(q2Cards, '本年已预缴')?.value} / ${cardOf(q2Cards, '本次应预缴')?.value}`)
    const q2Table = page.locator('.el-table').first()
    const q2Rows = (await q2Table.locator('.el-table__body tbody tr').allInnerTexts()).map(flat)
    const q2TableText = flat(await q2Table.innerText())
    check('切到 2027-04：预缴台账空态「还没有做过所得税预缴」（Q2 无单）',
      q2Rows.length === 0 && q2TableText.includes('还没有做过所得税预缴'),
      q2Rows.join(' || ') || q2TableText.slice(-120))
    await page.screenshot({ path: `${SHOTS}/03-income-tax-2027-04.png`, fullPage: true })
  } else {
    check('切到 2027-04：期间切换生效', false, q2Toolbar)
  }

  // ---------------------------------------------------------------- 8 税款缴纳页第五项（D7 一个缴纳入口）
  await pickMonth('2027-01')
  await page.goto(BASE + '/finance/tax-payment', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2800)
  const payCards = await metricCards()
  check('缴款页有「应交企业所得税」卡（副标带 2221-07）+「五项可缴合计」卡（M150 第五项）',
    !!cardOf(payCards, '应交企业所得税') && !!cardOf(payCards, '五项可缴合计'),
    payCards.map((c) => c.label).join('|'))
  check('2221-07 卡 = 0.00、五项可缴合计 = 0.00（已缴清）',
    Math.abs(num(cardOf(payCards, '应交企业所得税')?.value)) < 0.005
      && Math.abs(num(cardOf(payCards, '五项可缴合计')?.value)) < 0.005,
    `${cardOf(payCards, '应交企业所得税')?.value} / ${cardOf(payCards, '五项可缴合计')?.value}`)
  const payBody = flat(await page.locator('.el-card').first().innerText())
  check('缴款行有「所得税」字段 + 税款缴纳台账有「所得税」列头',
    payBody.includes('所得税') && payBody.includes('五项可缴合计'), payBody.slice(0, 200))
  const payTableHeader = flat(await page.locator('.el-table').nth(1).locator('.el-table__header').first().innerText())
  check('缴纳台账列头含「所得税」（M150 新增列）', payTableHeader.includes('所得税'), payTableHeader)
  const payPreview = (await getJson('/finance/tax-payment/preview?period=2027-01')).data || {}
  check('缴纳预览 paidTotal 755.06 = 262.08 税 + 492.98 所得税，paidIncomeTax 492.98',
    round4(payPreview.paidTotal) === 755.06 && round4(payPreview.paidIncomeTax) === 492.98,
    `paidTotal=${payPreview.paidTotal} incomeTax=${payPreview.paidIncomeTax}`)
  await page.screenshot({ path: `${SHOTS}/04-tax-payment-income-tax.png`, fullPage: true })

  // ---------------------------------------------------------------- 9 无前端错误
  check('没有 pageerror / console.error', errors.length === 0, errors.slice(0, 3).join(' | '))
  check('没有 code≠0 的接口响应', badApi.length === 0, badApi.slice(0, 3).join(' | '))
} finally {
  await browser.close()
}

console.log(`\n=== M150 浏览器回归：${pass} 通过 / ${fail} 失败 ===`)
if (fail > 0 || errors.length > 0 || badApi.length > 0) process.exitCode = 1
