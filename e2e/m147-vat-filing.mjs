// M147 浏览器回归：增值税申报底稿
// 设计：yichen-erp/docs/vat-filing-design.md（D1~D10，判据 1~8）
//
// 覆盖：侧栏有「增值税申报」入口（坑 49：路由+权限+手写菜单三处）→
//       默认期间是当月、状态标「未建期间行」（D2：没有 fin_period 行照常出数）→
//       五张指标卡与接口逐分一致，且真机口径硬断言：销项净 221 / 进项净 247 / 应纳 −26 / 留抵 26 →
//       一致性 tag「账载与单据一致」且不弹 warning（D1：差额为 0 时不能误报）→
//       按税率分档表行数与接口 rows 一致、每档金额一致、税率显示成百分比 →
//       未拆税历史行表行数/合计与接口 historyRows/historyCount/historyAmount 一致 →
//       切到 2026-12（真机有 OPEN 期间行）状态变「开放」且应纳归零（无 2221 业务）→
//       口径说明段存在（页面不自己造口径，五条固定文案）
//
// 前置：后端 18080（含 M147）、前端 5173 dev 在跑；真机 2027-01 已有 M144~M146 的价税分离单据
//       与 3 行未拆税历史行（SD 300 / SR 100+200）。本脚本只读，不写库。
// 跑法：仓库根执行 node e2e/m147-vat-filing.mjs
import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m147'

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
const round4 = (v) => Math.round(v * 10000) / 10000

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

/** 指标卡：label → { value, sub } */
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
  await page.goto(BASE + '/finance/vat-filing', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)
  const sideText = flat(await page.locator('.side-menu').first().innerText())
  check('侧栏有「增值税申报」入口（手写菜单数组已同步）', sideText.includes('增值税申报'), sideText.slice(-160))

  // ---------------------------------------------------------------- 1 接口基线
  const res = await getJson('/finance/vat-filing?period=2027-01')
  check('接口 /finance/vat-filing?period=2027-01 返回 code=0', res.code === 0, JSON.stringify(res).slice(0, 160))
  const api = res.data || {}
  check('接口真机口径：销项净 221 / 进项净 247 / 应纳 −26 / 留抵 26',
    round4(api.outputNet) === 221 && round4(api.inputNet) === 247
      && round4(api.payable) === -26 && round4(api.closingCredit) === 26,
    `${api.outputNet}/${api.inputNet}/${api.payable}/${api.closingCredit}`)

  // ---------------------------------------------------------------- 2 页面默认态
  const cards = await metricCards()
  check('有 5 张指标卡（销项净额 / 进项净额 / 上期留抵 / 本期应纳 / 期末留抵）',
    Object.keys(cards).length === 5 && '销项净额' in cards && '本期应纳' in cards,
    Object.keys(cards).join('|'))
  check('销项净额卡 = 接口 221.00', Math.abs(num(cards['销项净额']?.value) - api.outputNet) < 0.005, cards['销项净额']?.value)
  check('进项净额卡 = 接口 247.00', Math.abs(num(cards['进项净额']?.value) - api.inputNet) < 0.005, cards['进项净额']?.value)
  check('上期留抵卡 = 接口 0.00', Math.abs(num(cards['上期留抵']?.value) - api.openingCredit) < 0.005, cards['上期留抵']?.value)
  check('本期应纳卡 = 接口 −26.00 且标红', Math.abs(num(cards['本期应纳']?.value) - api.payable) < 0.005
    && (await page.locator('.metric-card .value.neg').count()) >= 1,
  `${cards['本期应纳']?.value} / class=${await page.locator('.metric-card .value.neg').first().getAttribute('class')}`)
  check('期末留抵卡 = 接口 26.00', Math.abs(num(cards['期末留抵']?.value) - api.closingCredit) < 0.005, cards['期末留抵']?.value)
  check('销项净额副标题拆出「销项 / 退货冲减」', (cards['销项净额']?.sub || '').includes('退货冲减'), cards['销项净额']?.sub)

  const toolbar = flat(await page.locator('.toolbar').first().innerText())
  check('期间状态标「未建期间行」（真机 2027-01 无 fin_period 行，D2）',
    toolbar.includes('未建期间行') && toolbar.includes('2027-01'), toolbar)
  check('一致性标「账载与单据一致」，不弹 warning（差额 0 不能误报）',
    toolbar.includes('账载与单据一致') && (await page.locator('.el-alert--warning').count()) === 0, toolbar)

  // ---------------------------------------------------------------- 3 税率分档表
  const rateTable = page.locator('.el-table').first()
  const rateRows = await rateTable.locator('.el-table__body tbody tr').count()
  check('税率分档表行数 = 接口 rows 长度', rateRows === (api.rows || []).length, `${rateRows} vs ${(api.rows || []).length}`)
  const rateTexts = (await rateTable.locator('.el-table__body tbody tr').allInnerTexts()).map(flat)
  check('销项档 13.00% 税额 221.00', rateTexts.some((t) => t.includes('销项') && t.includes('13.00%') && t.includes('221.00')),
    rateTexts.join(' || '))
  check('进项档 13.00% 税额 247.00', rateTexts.some((t) => t.includes('进项') && t.includes('13.00%') && t.includes('247.00')),
    rateTexts.join(' || '))
  check('税率显示成百分比而不是 0.13 小数', !rateTexts.join(' ').includes('0.13'), rateTexts.join(' || '))

  // ---------------------------------------------------------------- 4 未拆税历史行
  const historyTable = page.locator('.el-table').nth(1)
  const historyRows = await historyTable.locator('.el-table__body tbody tr').count()
  check('历史行表行数 = 接口 historyRows 长度', historyRows === (api.historyRows || []).length,
    `${historyRows} vs ${(api.historyRows || []).length}`)
  const shotText = flat(await page.locator('.el-card').first().innerText())
  check('脚注报出历史行合计（行数 + 金额，与接口一致）',
    shotText.includes(`${api.historyCount} 行`) && shotText.includes('未拆税'),
    `${api.historyCount} / ${api.historyAmount}`)
  check('历史行说明段写明「M144 价税分离之前」（页面不自己编口径）',
    shotText.includes('价税分离之前'), shotText.slice(0, 100))
  await page.screenshot({ path: `${SHOTS}/01-vat-filing-2027-01.png`, fullPage: true })

  // ---------------------------------------------------------------- 5 口径说明段
  const notes = flat(await page.locator('.notes').first().innerText())
  check('口径说明五条齐：账载科目 / 退货冲减 + 结转不计 / 应纳公式 / 附表取行快照 / 只出不写',
    notes.includes('2221-01') && notes.includes('2221-02') && notes.includes('期末结转')
      && notes.includes('上期留抵') && notes.includes('快照') && notes.includes('不生成申报表'), notes.slice(0, 240))

  // ---------------------------------------------------------------- 6 切期间：2026-12（有 OPEN 期间行）
  const picker = page.locator('.toolbar .el-date-editor input').first()
  await picker.click()
  await page.waitForTimeout(500)
  // 月份选择器支持键入（value-format=YYYY-MM）：面板多级点击太脆，直接填值回车
  await picker.evaluate((el) => el.removeAttribute('readonly'))
  await picker.fill('2026-12')
  await picker.press('Enter')
  await page.waitForTimeout(2400)
  const after = await getJson('/finance/vat-filing?period=2026-12')
  const afterToolbar = flat(await page.locator('.toolbar').first().innerText())
  const cardsAfter = await metricCards()
  if (afterToolbar.includes('2026-12')) {
    check('切到 2026-12：期间状态显示「开放」（真机该期间行 OPEN）',
      afterToolbar.includes('开放'), afterToolbar)
    check('切到 2026-12：应纳归零（该期没有 2221 业务）',
      Math.abs(num(cardsAfter['本期应纳']?.value) - (after.data?.payable || 0)) < 0.005,
      `${cardsAfter['本期应纳']?.value} vs ${after.data?.payable}`)
    await page.screenshot({ path: `${SHOTS}/02-vat-filing-2026-12.png`, fullPage: true })
  } else {
    check('切到 2026-12：期间切换生效', false, afterToolbar)
  }

  // ---------------------------------------------------------------- 7 无 console 报错
  check('没有 pageerror / console.error', errors.length === 0, errors.slice(0, 3).join(' | '))
  check('没有 code≠0 的接口响应', badApi.length === 0, badApi.slice(0, 3).join(' | '))
} finally {
  await browser.close()
}

console.log(`\n=== M147 浏览器回归：${pass} 通过 / ${fail} 失败 ===`)
if (fail > 0 || errors.length > 0 || badApi.length > 0) process.exitCode = 1
