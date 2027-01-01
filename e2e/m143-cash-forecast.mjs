import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

// M143 浏览器回归：资金计划（未来现金头寸预测）
// 设计：yichen-erp/docs/cash-forecast-design.md
//
// 覆盖：侧栏有「资金计划」入口（坑 49：菜单三处同改）→ 页面能进 →
//       基准日默认今天且被真正传给接口（坑 68：el-date-picker 挂载会回写清初值）→
//       桶表 8 行（7 档 + 无到期日，某档为 0 也不删行）→ 桶名来自后端 →
//       四张指标卡与接口一致 → 有缺口时红条点名桶与到期日 →
//       关「含逾期」后卡片按接口变、逾期行累计显示「不计入」（桶内金额照列）→
//       明细范围只收窄明细、不动汇总 → 类型筛选只留该类型 →
//       反证：早于账套的基准日被拒并弹错误提示（不是静默按今天算）→
//       无 pageerror / 无接口 code≠0
//
// 前置：后端 18080（含 M143，Flyway v107）、前端 5173 dev 在跑；真机有未结应收应付与票据。
// 本脚本不写库（只打 GET /finance/cash-forecast）。
// 跑法：仓库根执行 node e2e/m143-cash-forecast.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/finance/cash-forecast'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m143'
const TOO_EARLY = '2026-01-01' // 早于账套最早业务日期（2026-09-01），接口应 10001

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

async function forecast(qs = {}) {
  const q = new URLSearchParams({ asOf: today(), includeOverdue: 'true', days: '90', ...qs })
  const body = await getJson(`/finance/cash-forecast?${q}`)
  if (body.code !== 0) throw new Error(`cash-forecast code=${body.code} ${body.message}`)
  return body.data
}

const num = (text) => Number(String(text || '').replace(/[^0-9.\-]/g, '')) || 0

function today() {
  const d = new Date()
  return `${d.getFullYear()}-${`${d.getMonth() + 1}`.padStart(2, '0')}-${`${d.getDate()}`.padStart(2, '0')}`
}

async function cards(page) {
  const out = {}
  const items = page.locator('.metrics .metric-card')
  const cnt = await items.count()
  for (let i = 0; i < cnt; i++) {
    const item = items.nth(i)
    out[(await item.locator('.label').innerText()).trim()] = (await item.locator('.value').innerText()).trim()
  }
  return out
}

const cardValue = (all, label) => {
  const key = Object.keys(all).find((k) => k.replace(/\s/g, '') === label)
  return key ? all[key] : null
}

/** 点开 el-select 并挑可见下拉里的选项（坑 33：页面上会同时挂多个 popper） */
async function pickSelect(page, selectLocator, labelText) {
  await selectLocator.click()
  await page.waitForTimeout(700)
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

const rowCells = async (row) =>
  (await row.locator('td').allInnerTexts()).map((s) => s.replace(/\s+/g, ' ').trim())

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const ctx = await browser.newContext({ viewport: { width: 1560, height: 1000 } })
const page = await ctx.newPage()

page.on('pageerror', (e) => {
  const detail = e && e.stack ? e.stack : String((e && e.message) || e)
  errors.push(`pageerror@${page.url()}: ${detail.slice(0, 400)}`)
})
page.on('console', (m) => { if (m.type() === 'error') errors.push('console.error: ' + m.text().slice(0, 200)) })

const apiCalls = []
page.on('response', async (res) => {
  const url = res.url()
  if (!url.includes('/api/')) return
  if (url.includes('cash-forecast')) apiCalls.push(url)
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

  // ---------------------------------------------------------------- 1 侧栏入口（坑 49）
  await page.goto(BASE + '/finance/periods', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)
  const sideText = (await page.locator('.side-menu').first().innerText()).replace(/\s+/g, ' ')
  check('侧栏有「资金计划」入口', sideText.includes('资金计划'),
    sideText.slice(Math.max(0, sideText.indexOf('资金计划') - 16), sideText.indexOf('资金计划') + 16))

  // ---------------------------------------------------------------- 2 进页面
  await page.goto(BASE + ROUTE, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(3000)
  check('资金计划页面打开（/finance/cash-forecast）',
    (await page.locator('.metrics .metric-card').count()) === 4)

  const asOfShown = (await page.locator('.el-date-editor input').first().inputValue()).trim()
  check('基准日默认今天', asOfShown === today(), `${asOfShown} vs ${today()}`)
  const firstCall = apiCalls[0] || ''
  check('首屏请求真的带上了基准日（不是只有显示是今天，坑 68）',
    firstCall.includes(`asOf=${asOfShown}`), firstCall.split('?')[1] || firstCall)

  const base = await forecast()

  // ---------------------------------------------------------------- 3 桶表：8 行 + 桶名来自后端
  const bucketRows = page.locator('.el-table').first().locator('.el-table__body-wrapper tbody tr')
  const bucketCount = await bucketRows.count()
  check('桶表 8 行（7 档 + 无到期日，某档为 0 也保留）', bucketCount === 8,
    `页面 ${bucketCount} / 接口 ${(base.buckets || []).length}`)

  const firstCells = await rowCells(bucketRows.nth(0))
  check('第一行桶名来自后端', firstCells[0].includes(base.buckets[0].bucketLabel),
    `${firstCells[0]} vs ${base.buckets[0].bucketLabel}`)
  check('第一行流入/流出与接口一致',
    Math.abs(num(firstCells[1]) - Number(base.buckets[0].inflow)) < 0.005
    && Math.abs(num(firstCells[2]) - Number(base.buckets[0].outflow)) < 0.005,
    `页面 ${firstCells[1]}/${firstCells[2]} / 接口 ${base.buckets[0].inflow}/${base.buckets[0].outflow}`)

  const lastBucketText = (await bucketRows.nth(bucketCount - 1).innerText()).replace(/\s+/g, ' ')
  check('末行是「无到期日」且标「不计入」',
    lastBucketText.includes('无到期日') && lastBucketText.includes('不计入'), lastBucketText.slice(0, 100))

  // ---------------------------------------------------------------- 4 指标卡与接口一致
  const c1 = await cards(page)
  const expectCards = [
    ['起点余额', base.openingCash],
    ['未来流入', base.inflowTotal],
    ['未来流出', base.outflowTotal],
    ['期末头寸', base.positionEnd]
  ]
  for (const [label, value] of expectCards) {
    const shown = cardValue(c1, label)
    check(`指标卡「${label}」与接口一致`,
      shown != null && Math.abs(num(shown) - Number(value)) < 0.005, `页面 ${shown ?? '缺失'} / 接口 ${value}`)
  }

  // ---------------------------------------------------------------- 5 缺口红条
  const hasGap = (base.gaps || []).length > 0
  const dangerAlert = page.locator('.el-alert--error').first()
  if (hasGap) {
    const alertVisible = await dangerAlert.isVisible()
    const alertText = alertVisible ? (await dangerAlert.innerText()).replace(/\s+/g, ' ') : ''
    check('有缺口时出现红条（不是成功色）', alertVisible)
    check('红条点名桶与最早到期日',
      alertText.includes(base.gaps[0].bucketLabel) && alertText.includes(String(base.gaps[0].firstDueDate || '')),
      alertText.slice(0, 140))
    const tagText = (await page.locator('.toolbar .el-tag').allInnerTexts()).join(' ').replace(/\s+/g, ' ')
    check('工具栏出现「期末缺口」标签', tagText.includes('期末缺口'), tagText.slice(0, 100))
  } else {
    check('反证前提：真机当前无缺口（这条脚本按有缺口设计）', false,
      `positionEnd=${base.positionEnd}`)
  }

  await page.screenshot({ path: `${SHOTS}/01-overview.png`, fullPage: false })

  // ---------------------------------------------------------------- 6 关「含逾期」：卡片变、逾期行显示不计入
  const strict = await forecast({ includeOverdue: 'false' })
  check('关掉含逾期后接口口径确实变了（预期 end 更差，因为逾期应收不再进来）',
    Number(strict.positionEnd) < Number(base.positionEnd),
    `${base.positionEnd} → ${strict.positionEnd}`)

  await page.locator('.toolbar .el-switch').first().click()
  await page.waitForTimeout(2800)
  const c2 = await cards(page)
  check('卡片「期末头寸」跟着接口变（页面不需要手动刷新）',
    Math.abs(num(cardValue(c2, '期末头寸')) - Number(strict.positionEnd)) < 0.005,
    `页面 ${cardValue(c2, '期末头寸')} / 接口 ${strict.positionEnd}`)
  const overdueCells = await rowCells(bucketRows.nth(0))
  check('逾期行金额照列但累计显示「不计入」',
    overdueCells[4].includes('不计入') && Math.abs(num(overdueCells[1]) - Number(strict.buckets[0].inflow)) < 0.005,
    `累计=${overdueCells[4]} 流入=${overdueCells[1]} / 接口 ${strict.buckets[0].inflow}`)

  await page.screenshot({ path: `${SHOTS}/02-without-overdue.png`, fullPage: false })

  // 恢复含逾期，后面的明细检查走默认口径
  await page.locator('.toolbar .el-switch').first().click()
  await page.waitForTimeout(2800)

  // ---------------------------------------------------------------- 7 明细范围只收窄明细
  const detailTable = page.locator('.el-table').nth(2)
  const detailRows = detailTable.locator('.el-table__body-wrapper tbody tr')
  const detailAll = await detailRows.count()
  const narrowed = await forecast({ days: '30' })
  check('接口侧：days 只影响明细条数',
    (narrowed.items || []).length < (base.items || []).length
    && Math.abs(Number(narrowed.positionEnd) - Number(base.positionEnd)) < 0.005,
    `明细 ${(base.items || []).length} → ${(narrowed.items || []).length}，end 不变`)

  const daysSelect = page.locator('.toolbar .el-select').first()
  const picked = await pickSelect(page, daysSelect, '30 天内')
  check('明细范围可以切到 30 天内', picked)
  await page.waitForTimeout(2800)
  const detailAfter = await detailRows.count()
  check('切到 30 天内后明细行数变少', detailAfter < detailAll, `${detailAll} → ${detailAfter}`)
  const c3 = await cards(page)
  check('明细收窄后汇总卡片一动不动（口径：汇总永远全量）',
    Math.abs(num(cardValue(c3, '期末头寸')) - Number(base.positionEnd)) < 0.005,
    `页面 ${cardValue(c3, '期末头寸')} / 接口 ${base.positionEnd}`)

  await page.screenshot({ path: `${SHOTS}/03-days-30.png`, fullPage: false })

  // ---------------------------------------------------------------- 8 类型筛选
  const typeSelect = page.locator('.card-title:has-text("逐笔明细")').locator('..').locator('.el-select').first()
  const pickedType = await pickSelect(page, typeSelect, '未结应付')
  check('明细可以按类型筛到「未结应付」', pickedType)
  await page.waitForTimeout(1200)
  const typeTags = await detailTable.locator('.el-table__body-wrapper tbody tr .el-tag').allInnerTexts()
  check('筛完后明细只剩「未结应付」',
    typeTags.length > 0 && typeTags.every((t) => t.trim() === '未结应付'),
    [...new Set(typeTags.map((t) => t.trim()))].join('/'))

  // ---------------------------------------------------------------- 9 反证：早于账套的基准日必须被拒
  const early = await getJson(`/finance/cash-forecast?asOf=${TOO_EARLY}`)
  check('反证：早于账套的基准日被接口拒绝（10001，不是静默按今天算）',
    early.code === 10001, `code=${early.code} ${early.message || ''}`)

  const dateInput = page.locator('.el-date-editor input').first()
  await dateInput.fill(TOO_EARLY)
  await dateInput.press('Enter')
  await page.waitForTimeout(2200)
  const errMsg = (await page.locator('.el-message--error').allInnerTexts()).join(' ').replace(/\s+/g, ' ')
  check('页面把拒绝原因弹给用户（不是白屏）', errMsg.includes('基准日'), errMsg.slice(0, 120))

  // ---------------------------------------------------------------- 10 零错误
  check('无 pageerror / console.error', errors.length === 0, errors.slice(0, 2).join(' | '))
  // 反证那一次 10001 是预期内的，其余一律不许有
  const unexpected = badApi.filter((b) => !b.includes(TOO_EARLY) && !b.startsWith('10001'))
  check('除反证那一次外无接口 code≠0', unexpected.length === 0,
    `${unexpected.slice(0, 3).join(' | ')}${badApi.length ? ` （含预期 10001 ${badApi.length - unexpected.length} 条）` : ''}`)
} finally {
  await browser.close()
  console.log(`\n[RESULT] ${pass} passed / ${fail} failed`)
  if (fail > 0) process.exitCode = 1
}
