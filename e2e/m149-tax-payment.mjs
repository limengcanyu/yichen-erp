// M149 浏览器回归：增值税月末结转 + 税款缴纳 + 附加税费率配置
// 设计：yichen-erp/docs/tax-payment-design.md（D1~D10，判据 1~8）
//
// 覆盖：侧栏有「税款缴纳」入口（坑 49：路由+权限+手写菜单三处）→
//       接口基线：2027-01 销项 481 / 进项 247 / 应纳 234；结转 1 有效 + 1 已作废；缴纳已缴清（余额全 0，已缴 262.08）→
//       五张结转卡与接口逐分一致、应纳正数不标红 →
//       工具条「期间 2027-01 开放」+「已结转 VT20270102-002」+ 结转按钮置灰（D4 期间唯一）→
//       结转台账两行（POSTED 有凭证 PZ20270102-014、REVERSED 有作废日期，坑 63）→
//       五科目余额卡全 0（2221-07 所得税为 M150 新增第五项）+ 五项可缴合计 0（已缴清）→
//       「按余额填充」后合计 0、缴纳按钮置灰（D5 只统计正数余额）→
//       缴纳台账（M150 起含第五项所得税列）：2027-01 已有 2 有效（262.08 税 + 492.98 所得税）+ 2 已作废 →
//       口径说明六条 + 与 M147 底稿对应段（底稿应纳 234，已结转 是）→
//       切到零业务月份（真机 2026-12 无 2221 发生额）：无需结转、两张台账空提示 →
//       税率配置弹窗显示 7% / 3% / 2% 且「已配置」（D10 单行租户表）
//
// 前置：后端 18080（含 M149、Flyway v112）、前端 5173 dev 在跑；真机 2027-01 已走完
//       「结转 → 缴纳 → 反结转被拒 → 反缴纳 → 反结转 → 再结转 → 再缴纳」，当前为已缴清态。
//       本脚本只读，不写库（写链路已在真机验收用 curl 走完）。
// 跑法：仓库根执行 node e2e/m149-tax-payment.mjs
import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m149'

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
const num = (text) => Number(String(text || '').replace(/[^0-9.\-]/g, '')) || 0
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
  const list = await page.$$eval('.metric-card', (els) => els.map((e) => ({
    label: (e.querySelector('.label')?.textContent || '').trim(),
    value: (e.querySelector('.value')?.textContent || '').trim()
  })))
  return list
}
const cardOf = (cards, label) => cards.find((c) => c.label === label)

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate((t) => localStorage.setItem('token', t), token)
  await page.evaluate(() => localStorage.setItem('realName', 'admin'))

  // ---------------------------------------------------------------- 0 侧栏入口（坑 49）
  await page.goto(BASE + '/finance/tax-payment', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2800)
  const sideText = flat(await page.locator('.side-menu').first().innerText())
  check('侧栏有「税款缴纳」入口（手写菜单数组已同步）', sideText.includes('税款缴纳'), sideText.slice(-180))

  // ---------------------------------------------------------------- 1 接口基线
  const trRes = await getJson('/finance/tax-payment/transfer/preview?period=2027-01')
  check('接口 /finance/tax-payment/transfer/preview?period=2027-01 返回 code=0',
    trRes.code === 0, JSON.stringify(trRes).slice(0, 160))
  const tr = trRes.data || {}
  check('结转预览真机口径：销项 481 / 进项 247 / 应纳 234 / 留抵 0',
    round4(tr.outputNet) === 481 && round4(tr.inputNet) === 247 && round4(tr.payable) === 234,
    `${tr.outputNet}/${tr.inputNet}/${tr.payable}`)
  check('结转预览已存在有效单（D4 期间唯一）且期间未关账',
    !!tr.existingDocNo && tr.periodClosed === false && tr.skipped === false,
    `${tr.existingDocNo} / closed=${tr.periodClosed}`)

  const payRes = await getJson('/finance/tax-payment/preview?period=2027-01')
  const pay = payRes.data || {}
  check('缴纳预览：已缴清（五项余额全 0 / 五项可缴合计 0 / 已缴 755.06 = 262.08 税 + 492.98 所得税）',
    round4(pay.vatBalance) === 0 && round4(pay.cityBalance) === 0 && round4(pay.eduBalance) === 0
      && round4(pay.localEduBalance) === 0 && round4(pay.incomeTaxBalance) === 0
      && round4(pay.availableTotal) === 0 && round4(pay.paidTotal) === 755.06
      && round4(pay.paidIncomeTax) === 492.98,
    `${pay.vatBalance}/${pay.cityBalance}/${pay.eduBalance}/${pay.localEduBalance}/${pay.incomeTaxBalance} available=${pay.availableTotal} paid=${pay.paidTotal}`)
  check('缴纳预览 transferred=true 且带结转单号 / 底稿应纳 234',
    pay.transferred === true && !!pay.transferDocNo && round4(pay.payableFromFiling) === 234,
    `${pay.transferred} / ${pay.transferDocNo} / ${pay.payableFromFiling}`)

  const trList = (await getJson('/finance/tax-payment/transfer?period=2027-01')).data?.records || []
  const vtPosted = trList.find((r) => r.status === 'POSTED')
  const vtReversed = trList.find((r) => r.status === 'REVERSED')
  check('接口结转台账：一张有效单 + 一张已作废单',
    trList.length === 2 && !!vtPosted && !!vtReversed && !!vtReversed.reversedDate,
    trList.map((r) => `${r.docNo}:${r.status}`).join(','))
  const payList = (await getJson('/finance/tax-payment?period=2027-01')).data?.records || []
  const tfPosted = payList.filter((r) => r.status === 'POSTED')
  const tfReversed = payList.filter((r) => r.status === 'REVERSED')
  // M150 起缴款单多了「所得税」第五项：2027-01 有 2 张有效（262.08 税 + 492.98 所得税）+ 2 张已作废
  const tfVat = tfPosted.find((r) => round4(r.totalAmount) === 262.08)
  const tfIncome = tfPosted.find((r) => round4(r.totalAmount) === 492.98)
  check('接口缴纳台账：两张有效单（262.08 税 / 492.98 所得税）+ 两张已作废单',
    payList.length === 4 && !!tfVat && !!tfIncome && tfReversed.length === 2
      && tfReversed.every((r) => !!r.reversedDate),
    payList.map((r) => `${r.docNo}:${r.status}:${r.totalAmount}`).join(','))

  // ---------------------------------------------------------------- 2 结转五卡
  const cards = await metricCards()
  check('结转区 5 张指标卡（销项 / 进项 / 应纳 / 未交增值税余额 / 已缴合计）',
    cards.length >= 5 && !!cardOf(cards, '销项净额') && !!cardOf(cards, '未交增值税余额'),
    cards.map((c) => c.label).join('|'))
  check('销项净额卡 = 481.00', Math.abs(num(cardOf(cards, '销项净额')?.value) - 481) < 0.005,
    cardOf(cards, '销项净额')?.value)
  check('进项净额卡 = 247.00', Math.abs(num(cardOf(cards, '进项净额')?.value) - 247) < 0.005,
    cardOf(cards, '进项净额')?.value)
  check('本期应纳卡 = 234.00 且不标红（正数不移 danger 样式）',
    Math.abs(num(cardOf(cards, '本期应纳增值税')?.value) - 234) < 0.005
      && (await page.locator('.metric-card .value.neg').count()) === 0,
    `${cardOf(cards, '本期应纳增值税')?.value} / neg=${await page.locator('.metric-card .value.neg').count()}`)
  check('未交增值税余额卡 = 0.00（缴清后 2221-06 无余额）',
    Math.abs(num(cardOf(cards, '未交增值税余额')?.value)) < 0.005, cardOf(cards, '未交增值税余额')?.value)
  check('本期已缴合计卡 = 755.06（M150 起含所得税 492.98，不只是增值税与附加税）',
    Math.abs(num(cardOf(cards, '本期已缴合计')?.value) - 755.06) < 0.005, cardOf(cards, '本期已缴合计')?.value)
  check('本期已缴合计卡副标写明「含增值税、附加税与所得税」（M150 第五项）',
    flat(await page.locator('.metric-card').nth(4).innerText()).includes('所得税'),
    flat(await page.locator('.metric-card').nth(4).innerText()))

  // ---------------------------------------------------------------- 3 工具条与按钮态
  const toolbar = flat(await page.locator('.toolbar').first().innerText())
  check('工具条标「期间 2027-01 开放」', toolbar.includes('2027-01') && toolbar.includes('开放'), toolbar)
  check('工具条标「已结转 VT20270102-002」', toolbar.includes('已结转') && toolbar.includes(vtPosted?.docNo || '#'), toolbar)
  check('月末结转按钮置灰（期间已有有效单，D4）',
    (await page.getByRole('button', { name: /增值税月末结转/ }).first().isDisabled()) === true)

  // ---------------------------------------------------------------- 4 结转台账
  const transferTable = page.locator('.el-table').first()
  const vtRows = (await transferTable.locator('.el-table__body tbody tr').allInnerTexts()).map(flat)
  check('结转台账两行（有效单 + 已作废单）', vtRows.length === 2, vtRows.join(' || '))
  check('有效结转行：单号 + 2027-01 + 转入 234.00 + 凭证 PZ20270102-014 + 已结转',
    vtRows.some((t) => t.includes(vtPosted?.docNo || '#') && t.includes('2027-01') && t.includes('234.00')
      && t.includes(vtPosted?.voucherNo || '#') && t.includes('已结转')),
    vtRows.join(' || '))
  check('已作废结转行：状态「已作废」+ 作废日期可见（不是空白列，坑 63）',
    vtRows.some((t) => t.includes(vtReversed?.docNo || '#') && t.includes('已作废')
      && t.includes(vtReversed?.reversedDate || '#')),
    vtRows.join(' || '))

  // ---------------------------------------------------------------- 5 四科目余额卡 + 缴款行
  const payCards = cards.filter((c) => ['未交增值税', '应交城建税',
    '应交教育费附加', '应交地方教育附加', '应交企业所得税',
    '五项可缴合计'].includes(c.label))
  check('缴款区 6 张余额卡齐（未交增值税 / 城建税 / 教育费附加 / 地方教育附加 / 企业所得税 / 五项可缴合计，科目号在副标）', payCards.length === 6,
    payCards.map((c) => `${c.label}=${c.value}`).join('|'))
  check('五科目余额卡全 0.00（已缴清）',
    ['未交增值税', '应交城建税', '应交教育费附加',
      '应交地方教育附加', '应交企业所得税']
      .every((k) => Math.abs(num(cardOf(cards, k)?.value)) < 0.005),
    payCards.map((c) => `${c.label}=${c.value}`).join('|'))
  check('五项可缴合计卡 = 0.00（只统计正数余额，D5）',
    Math.abs(num(cardOf(cards, '五项可缴合计')?.value)) < 0.005, cardOf(cards, '五项可缴合计')?.value)

  await page.getByRole('button', { name: '按余额填充' }).first().click()
  await page.waitForTimeout(400)
  const payTotalText = flat(await page.locator('.pay-total').first().innerText())
  check('「按余额填充」后合计 0.00（余额已清零）', Math.abs(num(payTotalText)) < 0.005, payTotalText)
  check('缴纳税款按钮置灰（合计 0 不能提交）',
    (await page.getByRole('button', { name: /^缴纳税款$/ }).first().isDisabled()) === true)

  // ---------------------------------------------------------------- 6 缴纳台账
  const payTable = page.locator('.el-table').nth(1)
  const tfRows = (await payTable.locator('.el-table__body tbody tr').allInnerTexts()).map(flat)
  check('缴纳台账四行（2 有效 + 2 已作废）', tfRows.length === 4, tfRows.join(' || '))
  check('有效增值税缴款行：单号 + 增值税 234.00 + 附加 28.08 + 合计 262.08 + 凭证 + 已缴纳',
    tfRows.some((t) => t.includes(tfVat?.docNo || '#') && t.includes('234.00') && t.includes('28.08')
      && t.includes('262.08') && t.includes(tfVat?.voucherNo || '#') && t.includes('已缴纳')),
    tfRows.join(' || '))
  check('有效所得税缴款行：单号 + 所得税列 492.98 + 合计 492.98 + 凭证 + 已缴纳（M150 第五项）',
    tfRows.some((t) => t.includes(tfIncome?.docNo || '#') && t.includes('492.98')
      && t.includes(tfIncome?.voucherNo || '#') && t.includes('已缴纳')),
    tfRows.join(' || '))
  check('已作废缴纳行：状态「已作废」+ 作废日期可见（坑 63）',
    tfReversed.length === 2 && tfReversed.every((r) =>
      tfRows.some((t) => t.includes(r.docNo) && t.includes('已作废') && t.includes(r.reversedDate))),
    tfRows.join(' || '))
  check('缴纳方式显示中文「银行」而不是 BANK 原码',
    tfRows.every((t) => !t.includes('BANK')) && tfRows.some((t) => t.includes('银行')),
    tfRows.join(' || '))
  await page.screenshot({ path: `${SHOTS}/01-tax-payment-2027-01.png`, fullPage: true })

  // ---------------------------------------------------------------- 7 口径说明 + 底稿对应
  const notes = flat(await page.locator('.notes').first().innerText())
  check('口径说明六条齐（月末结转 / 底稿排除结转 / 留抵 / 缴纳方向 / 不关联计提 / 已缴不能反结转）',
    notes.includes('月末结转') && notes.includes('2221-06') && notes.includes('留抵')
      && notes.includes('1001') && notes.includes('计提') && notes.includes('反结转'), notes.slice(0, 260))
  const bodyText = flat(await page.locator('.el-card').first().innerText())
  check('与 M147 底稿对应段：底稿应纳 234.00 + 已结转「是」+ 结转单号',
    bodyText.includes('底稿应纳') && bodyText.includes('234.00') && bodyText.includes('已结转')
      && bodyText.includes(vtPosted?.docNo || '#'),
    bodyText.slice(bodyText.indexOf('底稿应纳'), bodyText.indexOf('底稿应纳') + 120))

  // ---------------------------------------------------------------- 8 税率配置弹窗（D10 单行租户表）
  await page.getByRole('button', { name: '税率配置' }).first().click()
  await page.waitForTimeout(900)
  const dialog = flat(await page.locator('.el-dialog').first().innerText())
  check('税率弹窗打开且标题「附加税费率配置」', dialog.includes('附加税费率配置'), dialog.slice(0, 120))
  check('城建税率下拉显示「市区 7%」（读的是配置行，不是写死默认）',
    dialog.includes('市区 7%'), dialog)
  const rateInputs = await page.locator('.el-dialog input').evaluateAll((els) => els.map((e) => e.value))
  check('教育费附加 / 地方教育附加输入框 = 0.0300 / 0.0200（真机已配置，不是空白）',
    rateInputs.some((v) => String(v).startsWith('0.03')) && rateInputs.some((v) => String(v).startsWith('0.02')),
    rateInputs.join('|'))
  check('弹窗不再提示「尚未配置」（D10 单行租户表已落库）', !dialog.includes('尚未配置'), dialog)
  await page.screenshot({ path: `${SHOTS}/02-rate-dialog.png`, fullPage: true })
  await page.getByRole('button', { name: '取消' }).first().click()
  await page.waitForTimeout(500)

  // ---------------------------------------------------------------- 9 切到零业务月份（2026-12 无 2221 发生额）
  const picker = page.locator('.toolbar .el-date-editor input').first()
  await picker.click()
  await page.waitForTimeout(500)
  await picker.evaluate((el) => el.removeAttribute('readonly'))
  await picker.fill('2026-12')
  await picker.press('Enter')
  await page.waitForTimeout(2600)
  const afterToolbar = flat(await page.locator('.toolbar').first().innerText())
  const afterTr = page.locator('.el-table').first()
  const afterTrRows = (await afterTr.locator('.el-table__body tbody tr').allInnerTexts()).map(flat)
  if (afterToolbar.includes('2026-12')) {
    check('切到 2026-12：工具条标「无需结转」（零业务不出凭证，D6）',
      afterToolbar.includes('无需结转'), afterToolbar)
    check('切到 2026-12：结转台账空提示「本期还没做月末结转」',
      afterTrRows.length === 0, afterTrRows.join(' || '))
    const emptyText = flat(await afterTr.innerText())
    check('切到 2026-12：空态文案可见「本期还没做月末结转」', emptyText.includes('本期还没做月末结转'),
      emptyText.slice(-120))
    const afterCards = await metricCards()
    check('切到 2026-12：应纳 0.00 + 已缴合计 0.00',
      Math.abs(num(cardOf(afterCards, '本期应纳增值税')?.value)) < 0.005
        && Math.abs(num(cardOf(afterCards, '本期已缴合计')?.value)) < 0.005,
      `${cardOf(afterCards, '本期应纳增值税')?.value} / ${cardOf(afterCards, '本期已缴合计')?.value}`)
    check('切到 2026-12：结转按钮置灰（skipped 不出单）',
      (await page.getByRole('button', { name: /增值税月末结转/ }).first().isDisabled()) === true)
    await page.screenshot({ path: `${SHOTS}/03-tax-payment-2026-12.png`, fullPage: true })
  } else {
    check('切到 2026-12：期间切换生效', false, afterToolbar)
  }

  // ---------------------------------------------------------------- 10 无前端错误
  check('没有 pageerror / console.error', errors.length === 0, errors.slice(0, 3).join(' | '))
  check('没有 code≠0 的接口响应', badApi.length === 0, badApi.slice(0, 3).join(' | '))
} finally {
  await browser.close()
}

console.log(`\n=== M149 浏览器回归：${pass} 通过 / ${fail} 失败 ===`)
if (fail > 0 || errors.length > 0 || badApi.length > 0) process.exitCode = 1
