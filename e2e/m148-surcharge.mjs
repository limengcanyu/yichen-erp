// M148 浏览器回归：附加税费计提
// 设计：yichen-erp/docs/surcharge-provision-design.md（D1~D10，判据 1~8）
//
// 覆盖：侧栏有「附加税费计提」入口（坑 49：路由+权限+手写菜单三处）→
//       接口基线：真机 2027-01 基数 234（应纳增值税），城建 16.38 / 教育 7.02 / 地方 4.68 / 合计 28.08 →
//       五张指标卡与接口逐分一致、应纳为正不标红 →
//       「已计提 SF...」tag + 计提按钮置灰（期间唯一：有单就不能再提，D4）→
//       三项明细表三行 + 合计行 = 接口 totalAmount，应交科目列写 2221-03/04/05（D3）→
//       台账两行：POSTED 单 + REVERSED 单（作废日期单独显示，坑 63）→
//       切到零业务/留抵月份（真机 2026-12 无 2221 发生额）：提示「无需计提」且计提按钮置灰（D6）→
//       口径说明六条（基数同源 / 三档税率 / 分项取整 / 凭证方向 / 留抵不建单 / 不做消费税与缴税）
//
// 前置：后端 18080（含 M148）、前端 5173 dev 在跑；真机 2027-01 已计提 SF20270102-001（已作废）
//       与 SF20270102-002（有效）。本脚本只读，不写库——写链路已在真机验收用手测走完。
// 跑法：仓库根执行 node e2e/m148-surcharge.mjs
import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m148'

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
    value: (e.querySelector('.value')?.textContent || '').trim(),
    sub: (e.querySelector('.sub')?.textContent || '').trim()
  })))
  return Object.fromEntries(list.map((c) => [c.label, c]))
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate((t) => localStorage.setItem('token', t), token)
  await page.evaluate(() => localStorage.setItem('realName', 'admin'))

  // ---------------------------------------------------------------- 0 侧栏入口（坑 49）
  await page.goto(BASE + '/finance/surcharge-provision', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)
  const sideText = flat(await page.locator('.side-menu').first().innerText())
  check('侧栏有「附加税费计提」入口（手写菜单数组已同步）', sideText.includes('附加税费计提'), sideText.slice(-160))

  // ---------------------------------------------------------------- 1 接口基线
  const res = await getJson('/finance/surcharge-provision/preview?period=2027-01')
  check('接口 /finance/surcharge-provision/preview?period=2027-01 返回 code=0', res.code === 0, JSON.stringify(res).slice(0, 160))
  const api = res.data || {}
  check('接口真机口径：基数 234 / 城建 16.38 / 教育 7.02 / 地方 4.68 / 合计 28.08',
    round4(api.baseAmount) === 234 && round4(api.cityTax) === 16.38
      && round4(api.eduTax) === 7.02 && round4(api.localEduTax) === 4.68 && round4(api.totalAmount) === 28.08,
    `${api.baseAmount}/${api.cityTax}/${api.eduTax}/${api.localEduTax}/${api.totalAmount}`)
  check('接口 skipped=false 且已有有效单（D4 期间唯一）',
    api.skipped === false && !!api.existingDocNo, `${api.skipped} / ${api.existingDocNo}`)

  const listRes = await getJson('/finance/surcharge-provision?period=2027-01')
  const apiRows = listRes.data?.records || []
  const posted = apiRows.find((r) => r.status === 'POSTED')
  const reversed = apiRows.find((r) => r.status === 'REVERSED')
  check('接口台账：一张有效单 + 一张已作废单',
    apiRows.length === 2 && !!posted && !!reversed && !!reversed.reversedDate,
    apiRows.map((r) => `${r.docNo}:${r.status}`).join(','))
  check('已作废单的作废日期单独存列（坑 63）', !!reversed?.reversedDate, reversed?.reversedDate)

  // ---------------------------------------------------------------- 2 页面指标卡
  const cards = await metricCards()
  check('有 5 张指标卡（销项净额 / 进项净额 / 上期留抵 / 本期应纳增值税 / 附加税费合计）',
    Object.keys(cards).length === 5 && '本期应纳增值税' in cards && '本期附加税费合计' in cards,
    Object.keys(cards).join('|'))
  check('销项净额卡 = 接口 481.00', Math.abs(num(cards['销项净额']?.value) - api.outputNet) < 0.005, cards['销项净额']?.value)
  check('进项净额卡 = 接口 247.00', Math.abs(num(cards['进项净额']?.value) - api.inputNet) < 0.005, cards['进项净额']?.value)
  check('本期应纳卡 = 接口 234.00 且不标红（正数不进 danger 样式）',
    Math.abs(num(cards['本期应纳增值税']?.value) - api.payable) < 0.005
      && (await page.locator('.metric-card .value.neg').count()) === 0,
    `${cards['本期应纳增值税']?.value} / neg=${await page.locator('.metric-card .value.neg').count()}`)
  check('附加税费合计卡 = 接口 28.08',
    Math.abs(num(cards['本期附加税费合计']?.value) - api.totalAmount) < 0.005, cards['本期附加税费合计']?.value)

  const toolbar = flat(await page.locator('.toolbar').first().innerText())
  check('工具条标「已计提 SF...」且期间开放（真机 2027-01 未关账）',
    toolbar.includes('已计提') && toolbar.includes(posted?.docNo || '') && toolbar.includes('开放'), toolbar)
  check('计提按钮置灰（期间已有有效单，不能重复提，D4）',
    (await page.getByRole('button', { name: /计提附加税费/ }).first().isDisabled()) === true)

  // ---------------------------------------------------------------- 3 三项明细表
  const taxTable = page.locator('.el-table').first()
  const taxRows = (await taxTable.locator('.el-table__body tbody tr').allInnerTexts()).map(flat)
  check('三项明细表 = 城建 / 教育费附加 / 地方教育附加 三行', taxRows.length === 3, `${taxRows.length}`)
  check('城建行 7.00% + 16.38 + 2221-03',
    taxRows.some((t) => t.includes('城市维护建设税') && t.includes('7.00%') && t.includes('16.38') && t.includes('2221-03')),
    taxRows.join(' || '))
  check('教育费附加行 3.00% + 7.02 + 2221-04',
    taxRows.some((t) => t.includes('教育费附加') && t.includes('3.00%') && t.includes('7.02') && t.includes('2221-04')),
    taxRows.join(' || '))
  check('地方教育附加行 2.00% + 4.68 + 2221-05',
    taxRows.some((t) => t.includes('地方教育附加') && t.includes('2.00%') && t.includes('4.68') && t.includes('2221-05')),
    taxRows.join(' || '))
  check('税率显示成百分比而不是 0.07 小数', !taxRows.join(' ').includes('0.07'), taxRows.join(' || '))
  const summaryText = flat(await taxTable.locator('.el-table__footer').innerText().catch(() => ''))
  check('合计行 = 28.08（合计 = Σ 三项，D3 分项取整）', summaryText.includes('28.08'), summaryText)

  // ---------------------------------------------------------------- 4 台账
  const histTable = page.locator('.el-table').nth(1)
  const histRows = (await histTable.locator('.el-table__body tbody tr').allInnerTexts()).map(flat)
  check('台账两行（有效单 + 已作废单）', histRows.length === 2, histRows.join(' || '))
  check('有效单行：单号 + 已计提 + 基数 234 + 合计 28.08',
    histRows.some((t) => t.includes(posted?.docNo || '#') && t.includes('已计提') && t.includes('234.00') && t.includes('28.08')),
    histRows.join(' || '))
  check('已作废单行：状态「已作废」+ 作废日期可见（不是空白列）',
    histRows.some((t) => t.includes(reversed?.docNo || '#') && t.includes('已作废') && t.includes(reversed?.reversedDate || '#')),
    histRows.join(' || '))
  await page.screenshot({ path: `${SHOTS}/01-surcharge-2027-01.png`, fullPage: true })

  // ---------------------------------------------------------------- 5 口径说明段
  const notes = flat(await page.locator('.notes').first().innerText())
  check('口径说明六条齐：基数同源 / 三档税率 / 分项取整 / 凭证方向 / 留抵不建单 / 不做消费税与缴税',
    notes.includes('增值税申报底稿') && notes.includes('7%') && notes.includes('分')
      && notes.includes('6403') && notes.includes('2221-03') && notes.includes('留抵')
      && notes.includes('消费税'), notes.slice(0, 240))

  // ---------------------------------------------------------------- 6 切到零业务月份（2026-12 无 2221 发生额）
  const picker = page.locator('.toolbar .el-date-editor input').first()
  await picker.click()
  await page.waitForTimeout(500)
  await picker.evaluate((el) => el.removeAttribute('readonly'))
  await picker.fill('2026-12')
  await picker.press('Enter')
  await page.waitForTimeout(2400)
  const after = await getJson('/finance/surcharge-provision/preview?period=2026-12')
  const afterToolbar = flat(await page.locator('.toolbar').first().innerText())
  const afterCards = await metricCards()
  if (afterToolbar.includes('2026-12')) {
    check('切到 2026-12：接口 skipped=true（留抵月份不建单，D6）', after.data?.skipped === true,
      JSON.stringify(after.data || {}).slice(0, 160))
    check('切到 2026-12：页面提示「无需计提」',
      afterToolbar.includes('无需计提'), afterToolbar)
    check('切到 2026-12：应纳 ≤ 0（零业务与留抵都不建单，D6）',
      num(afterCards['本期应纳增值税']?.value) <= 0,
      afterCards['本期应纳增值税']?.value)
    check('切到 2026-12：接口给出 skipped 原因（不是空串）',
      !!String(after.data?.reason || '').trim(), after.data?.reason)
    check('切到 2026-12：附加税费合计 0.00',
      Math.abs(num(afterCards['本期附加税费合计']?.value)) < 0.005, afterCards['本期附加税费合计']?.value)
    check('切到 2026-12：计提按钮置灰（skipped 不出单）',
      (await page.getByRole('button', { name: /计提附加税费/ }).first().isDisabled()) === true)
    await page.screenshot({ path: `${SHOTS}/02-surcharge-2026-12.png`, fullPage: true })
  } else {
    check('切到 2026-12：期间切换生效', false, afterToolbar)
  }

  // ---------------------------------------------------------------- 7 无前端错误
  check('没有 pageerror / console.error', errors.length === 0, errors.slice(0, 3).join(' | '))
  check('没有 code≠0 的接口响应', badApi.length === 0, badApi.slice(0, 3).join(' | '))
} finally {
  await browser.close()
}

console.log(`\n=== M148 浏览器回归：${pass} 通过 / ${fail} 失败 ===`)
if (fail > 0 || errors.length > 0 || badApi.length > 0) process.exitCode = 1
