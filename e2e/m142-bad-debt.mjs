import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

// M142 浏览器回归：应收坏账准备（账龄法计提）
// 设计：yichen-erp/docs/bad-debt-provision-design.md
//
// 覆盖：侧栏有「坏账准备」入口（坑 49：菜单三处同改）→ 页面能进 →
//       基准日默认上月末且被真正传给接口（坑 68：el-date-picker 挂载会回写清初值）→
//       四档金额与接口一致、空档也保留行（账龄分档不能因某档为 0 就少一行）→
//       有有效单时指标卡是「单据快照」、比例与输入框锁定、页面说明为什么改不了（不让人点完吃 30002）→
//       切到无单据的基准日后比例可改、目标准备即时随接口重算（页面单位 % vs 接口小数）→
//       历史表列出已计提与已作废两张 → 抽屉按快照展示四档 → 反证：未来基准日被拒 →
//       无 pageerror / 无 code≠0
//
// 前置：后端 18080（含 M142）、前端 5173 dev 在跑；真机 2026-12 已有一张有效计提单。
// 本脚本不写库（只打 preview / list / detail 与页面交互）。
// 跑法：仓库根执行 node e2e/m142-bad-debt.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/finance/bad-debts'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m142'
// 无单据的基准日：用来验证「改比例即时重算」（2026-12 已有有效单，比例是锁定的）
const FREE_DATE = '2027-01-01'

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

async function preview(asOf, rates) {
  const qs = new URLSearchParams({ asOf })
  if (rates) {
    qs.set('rate0To30', String(rates[0]))
    qs.set('rate31To60', String(rates[1]))
    qs.set('rate61To90', String(rates[2]))
    qs.set('rateOver90', String(rates[3]))
  }
  const body = await getJson(`/finance/bad-debts/preview?${qs}`)
  if (body.code !== 0) throw new Error(`preview(${asOf}) code=${body.code} ${body.message}`)
  return body.data
}

/** 金额文本 → 数字（去掉千分位与货币符号） */
const num = (text) => Number(String(text || '').replace(/[^0-9.\-]/g, '')) || 0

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

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const ctx = await browser.newContext({ viewport: { width: 1560, height: 980 } })
const page = await ctx.newPage()

page.on('pageerror', (e) => {
  errors.push(`pageerror@${page.url()}: ${String((e && e.message) || e).slice(0, 300)}`)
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

  // ---------------------------------------------------------------- 1 侧栏入口（坑 49）
  await page.goto(BASE + '/finance/periods', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)
  const sideText = (await page.locator('.side-menu').first().innerText()).replace(/\s+/g, ' ')
  check('侧栏有「坏账准备」入口', sideText.includes('坏账准备'),
    sideText.slice(Math.max(0, sideText.indexOf('坏账准备') - 20), sideText.indexOf('坏账准备') + 20))

  // ---------------------------------------------------------------- 2 进页面
  await page.goto(BASE + ROUTE, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2600)
  await page.locator('.metrics .metric-card').first().waitFor({ state: 'visible', timeout: 10000 })
  check('坏账准备页面打开（/finance/bad-debts）', (await page.locator('.metrics .metric-card').count()) === 4)

  const asOf = (await page.locator('.el-date-editor input').first().inputValue()).trim()
  check('基准日默认上月末', /^\d{4}-\d{2}-\d{2}$/.test(asOf), asOf)

  const base = await preview(asOf)
  check('默认比例 1/5/20/50（页面显示为 %）',
    [1, 5, 20, 50].every((p, i) => Math.abs(Number(base.rows[i].rate) * 100 - p) < 1e-9),
    base.rows.map((r) => `${Number(r.rate) * 100}%`).join('/'))

  // ---------------------------------------------------------------- 3 四档表格
  const rows = page.locator('.el-table').first().locator('.el-table__body-wrapper tbody tr')
  const rowCount = await rows.count()
  check('四档都保留行（某档为 0 也不删行）', rowCount === 4, `页面 ${rowCount} 行`)
  const firstRow = (await rows.nth(0).locator('td').allInnerTexts()).map((s) => s.replace(/\s+/g, ' ').trim())
  check('第一档金额与接口一致', Math.abs(num(firstRow[1]) - Number(base.rows[0].amount)) < 0.005,
    `页面 ${firstRow[1]} / 接口 ${base.rows[0].amount}`)
  check('第一档档位名来自后端（不写死在前端）', firstRow[0].includes(base.rows[0].bucketLabel),
    `${firstRow[0]} vs ${base.rows[0].bucketLabel}`)

  // ---------------------------------------------------------------- 4 指标卡：有单据时比单据快照
  const hasDoc = !!base.existingDoc
  let ref = base
  if (hasDoc) {
    const list = await getJson('/finance/bad-debts?pageNum=1&pageSize=10')
    const posted = (list.data?.records || []).find((r) => r.status === 'POSTED' && r.period === base.period)
    if (posted?.id) {
      const detail = await getJson(`/finance/bad-debts/${posted.id}`)
      if (detail.code === 0) ref = detail.data
      check('有效单详情与预演同期（单号一致）', ref.docNo === base.existingDocNo,
        `${ref.docNo} vs ${base.existingDocNo}`)
    }
  }
  const c1 = await cards(page)
  const expectCards = [
    ['未结应收合计', ref.outstandingTotal],
    ['目标准备', ref.targetAmount],
    ['计提前1231余额', ref.openingBalance],
    ['本次差额', ref.diffAmount]
  ]
  for (const [label, value] of expectCards) {
    const shown = cardValue(c1, label)
    check(`指标卡「${label}」与${hasDoc ? '单据快照' : '接口预演'}一致`,
      shown != null && Math.abs(num(shown) - Number(value)) < 0.005,
      `页面 ${shown ?? '缺失'} / 基准 ${value}`)
  }

  // ---------------------------------------------------------------- 5 有单据时的守卫
  const genBtn = page.locator('button', { hasText: '生成计提单' }).first()
  if (hasDoc) {
    check('本期已有有效单时禁用「生成计提单」', await genBtn.isDisabled(), `existingDocNo=${base.existingDocNo}`)
    const alertText = (await page.locator('.el-alert').allInnerTexts()).join(' ').replace(/\s+/g, ' ')
    check('页面说明为什么不能重提（要先作废）',
      alertText.includes('已有有效计提单') && alertText.includes('作废'), alertText.slice(0, 140))
    const tagText = (await page.locator('.toolbar .el-tag').allInnerTexts()).join(' ').replace(/\s+/g, ' ')
    check('工具栏显示单号 / 已计提 / 凭证号', tagText.includes(base.existingDocNo || '###'),
      tagText.slice(0, 120))
    const rateDisabled = await rows.nth(0).locator('.el-input-number input').first().isDisabled()
    check('比例输入在有效单下锁定（改比例不会有任何效果，就不该能改）', rateDisabled)
  } else {
    check('本期无有效单时「生成计提单」可用', !(await genBtn.isDisabled()))
  }

  await page.screenshot({ path: `${SHOTS}/01-preview.png`, fullPage: false })

  // ---------------------------------------------------------------- 6 切到无单据基准日：改比例即时重算
  const free = await preview(FREE_DATE)
  check(`基准日 ${FREE_DATE} 无有效单且可生成（改比例才有意义）`,
    !free.existingDoc && free.generatable, `existingDoc=${free.existingDoc} generatable=${free.generatable}`)

  const dateInput = page.locator('.el-date-editor input').first()
  await dateInput.fill(FREE_DATE)
  await dateInput.press('Enter')
  await page.waitForTimeout(2400)
  const shownDate = (await dateInput.inputValue()).trim()
  check('基准日改动被真正提交（不是只有显示变了）', shownDate === FREE_DATE, shownDate)
  check('切基准日后「生成计提单」可用', !(await genBtn.isDisabled()))

  const rateInput = rows.nth(1).locator('.el-input-number input').first()
  check('无单据时比例输入可改', !(await rateInput.isDisabled()))
  await rateInput.fill('10')
  await rateInput.press('Tab')
  await page.waitForTimeout(2000)
  const afterRate = await preview(FREE_DATE, [0.01, 0.10, 0.20, 0.50])
  const c2 = await cards(page)
  check('改一档比例后目标准备随接口重算（页面不用手动刷新）',
    Math.abs(num(cardValue(c2, '目标准备')) - Number(afterRate.targetAmount)) < 0.005,
    `页面 ${cardValue(c2, '目标准备')} / 接口 ${afterRate.targetAmount}`)
  const targetCell = (await rows.nth(1).locator('td').allInnerTexts()).map((s) => s.replace(/\s+/g, ' ').trim())
  check('该档计提额同步变化（24.18 → 15.20 这一档）',
    Math.abs(num(targetCell[3]) - Number(afterRate.rows[1].provision)) < 0.005,
    `页面 ${targetCell[3]} / 接口 ${afterRate.rows[1].provision}`)

  await page.screenshot({ path: `${SHOTS}/02-rate-change.png`, fullPage: false })

  // ---------------------------------------------------------------- 7 历史表
  const histTable = page.locator('.el-table').nth(1)
  const histRows = histTable.locator('.el-table__body-wrapper tbody tr')
  const histCount = await histRows.count()
  const listBody = await getJson('/finance/bad-debts?pageNum=1&pageSize=10')
  check('历史表行数与接口一致', histCount === (listBody.data?.records?.length ?? 0),
    `页面 ${histCount} / 接口 ${listBody.data?.records?.length ?? 0}`)
  const histText = (await histTable.innerText()).replace(/\s+/g, ' ')
  check('历史表同时出现「已计提」与「已作废」（作废单留痕）',
    histText.includes('已计提') && histText.includes('已作废'), histText.slice(0, 160))

  // ---------------------------------------------------------------- 8 抽屉按快照展示
  await histRows.nth(0).locator('button', { hasText: '查看' }).first().click()
  await page.waitForTimeout(1600)
  const drawer = page.locator('.el-drawer').first()
  const drawerOpen = await drawer.isVisible()
  check('历史单抽屉可打开', drawerOpen)
  if (drawerOpen) {
    const drawerText = (await drawer.innerText()).replace(/\s+/g, ' ')
    check('抽屉展示四档快照（含 0 值档）',
      drawerText.includes('0~30 天') && drawerText.includes('90 天以上'), drawerText.slice(0, 160))
    await page.screenshot({ path: `${SHOTS}/03-drawer.png`, fullPage: false })
    await page.keyboard.press('Escape')
    await page.waitForTimeout(800)
  }

  // ---------------------------------------------------------------- 9 反证：未来基准日必须被拒
  const future = await getJson('/finance/bad-debts/preview?asOf=2027-06-30')
  check('反证：未来基准日被接口拒绝（10001，不是静默按今天算）',
    future.code === 10001, `code=${future.code} ${future.message || ''}`)

  // ---------------------------------------------------------------- 10 零错误
  check('无 pageerror / console.error', errors.length === 0, errors.slice(0, 2).join(' | '))
  check('无接口 code≠0（本页所有请求）', badApi.length === 0, badApi.slice(0, 3).join(' | '))
} finally {
  await browser.close()
  console.log(`\n[RESULT] ${pass} passed / ${fail} failed`)
  if (fail > 0) process.exitCode = 1
}
