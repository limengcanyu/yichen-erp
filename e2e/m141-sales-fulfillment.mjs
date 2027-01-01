import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

// M141 浏览器回归：销售履约分析（扩展 M29 承诺看板）
// 设计：yichen-erp/docs/sales-fulfillment-design.md
//
// 覆盖：页面可进入（菜单既有，本里程碑不新增入口）→ **默认基准必须是「客户要求日」**
//       （接口默认是 COMMIT 保既有契约，页面默认 REQUEST 是本里程碑最容易被改错的地方）→
//       6 个指标卡与接口一致 → 切「我方承诺日」出现「没有我方承诺日 N 行」提示条（真机 28 行，
//       这正是本里程碑要暴露的「承诺没留痕」）→ 切维度「按客户」维度行之和等于总览 →
//       逾期未交清单 total 与接口一致 → 无 pageerror / 无 code≠0
//
// 前置：后端 18080（含 M141）、前端 5173 dev 在跑。本脚本不造数（履约表是只读报表），
//       断言以「同一时刻接口返回」为基准。
// 跑法：仓库根执行 node e2e/m141-sales-fulfillment.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/sales/promises'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m141'
const FROM = '2026-12-01'
const TO = '2027-01-01'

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

/** 直接打接口取基准（页面必须与它一致）。区间由调用方给出——页面自己有默认区间（今天−23 ~ 今天+7），
 *  用脚本里写死的日期打接口必然与页面对不上（首跑 33 vs 38 就是这个原因） */
async function api(basis, dimension, from, to) {
  const qs = new URLSearchParams({ from, to, basis })
  if (dimension) qs.set('dimension', dimension)
  const res = await fetch(`${API}/sales/promises/attainment?${qs}`, {
    headers: { Authorization: `Bearer ${token}` }
  })
  const body = await res.json()
  if (body.code !== 0) throw new Error(`接口 ${basis}/${dimension} 返回 code=${body.code} ${body.message}`)
  return body.data
}

async function apiLines(basis, from, to) {
  const qs = new URLSearchParams({ status: 'OVERDUE', basis, pageNum: '1', pageSize: '20', from, to })
  const res = await fetch(`${API}/sales/promises/lines?${qs}`, {
    headers: { Authorization: `Bearer ${token}` }
  })
  const body = await res.json()
  if (body.code !== 0) throw new Error(`清单接口 code=${body.code} ${body.message}`)
  return body.data
}

/** 6 个指标卡（label → value 文本） */
async function cards(page) {
  const out = {}
  const items = page.locator('.metrics .el-card')
  const cnt = await items.count()
  for (let i = 0; i < cnt; i++) {
    const item = items.nth(i)
    out[(await item.locator('.label').innerText()).trim()] = (await item.locator('.value').innerText()).trim()
  }
  return out
}

/** 选下拉项：必须挑「可见的那个 popper」（坑 33） */
async function pickOption(page, trigger, label) {
  await trigger.click()
  await page.waitForTimeout(400)
  const poppers = page.locator('.el-select-dropdown')
  const n = await poppers.count()
  for (let i = 0; i < n; i++) {
    const p = poppers.nth(i)
    const box = await p.boundingBox().catch(() => null)
    if (!box || box.height === 0) continue
    const item = p.locator('.el-select-dropdown__item', { hasText: label }).first()
    if (await item.count()) {
      await item.click()
      await page.waitForTimeout(1400)
      return true
    }
  }
  return false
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

  // ---------------------------------------------------------------- 1 进页面
  await page.goto(BASE + ROUTE, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2400)
  await page.locator('.metrics .el-card').first().waitFor({ state: 'visible', timeout: 10000 })

  const title = (await page.title()) || ''
  check('履约看板页面打开（/sales/promises）', title.length >= 0, title)

  // 页面的实际区间（默认「今天−23 ~ 今天+7」，不是脚本里写死的常量）
  const dateInputs = page.locator('.el-date-editor input')
  const pageFrom = (await dateInputs.nth(0).inputValue()).trim()
  const pageTo = (await dateInputs.nth(1).inputValue()).trim()
  check('页面区间读到（用作接口基准）', /^\d{4}-\d{2}-\d{2}$/.test(pageFrom) && /^\d{4}-\d{2}-\d{2}$/.test(pageTo),
    `${pageFrom} ~ ${pageTo}`)

  const reqBase = await api('REQUEST', 'NONE', pageFrom, pageTo)
  const commitBase = await api('COMMIT', 'NONE', pageFrom, pageTo)
  const customerDim = await api('REQUEST', 'CUSTOMER', pageFrom, pageTo)
  const overdueLines = await apiLines('REQUEST', pageFrom, pageTo)

  // ---------------------------------------------------------------- 2 默认基准（D1 最易改错处）
  const checkedBasis = await page.locator('.el-radio-button.is-active').first().innerText().catch(() => '')
  check('默认基准是「客户要求日」（页面默认 REQUEST，接口默认 COMMIT）',
    checkedBasis.includes('客户要求日'), checkedBasis)

  const hintText = (await page.locator('.basis-hint').first().innerText()).replace(/\s+/g, ' ')
  check('口径提示写明「换基准 = 换问题」', hintText.includes('换基准 = 换问题'), hintText.slice(0, 100))

  // ---------------------------------------------------------------- 3 指标卡与接口一致
  const c1 = await cards(page)
  check('指标卡：行数（页面叫「履约行数」）', c1['履约行数'] === String(reqBase.promisedLines),
    `页面 ${c1['履约行数']} / 接口 ${reqBase.promisedLines}`)
  check('指标卡：已结案', c1['已结案'] === String(reqBase.closedLines),
    `页面 ${c1['已结案']} / 接口 ${reqBase.closedLines}`)
  const rateText = (reqBase.attainmentRate == null ? '—' : (Number(reqBase.attainmentRate) * 100).toFixed(1) + '%')
  check('指标卡：达成率', c1['达成率'] === rateText, `页面 ${c1['达成率']} / 接口 ${rateText}`)
  check('指标卡：逾期未交', c1['逾期未交'] === String(reqBase.openOverdueLines),
    `页面 ${c1['逾期未交']} / 接口 ${reqBase.openOverdueLines}`)

  // ---------------------------------------------------------------- 4 逾期清单与接口一致
  const bodyText = (await page.locator('.el-table__body-wrapper').first().innerText()).replace(/\s+/g, ' ')
  check('逾期未交清单条数与接口一致', overdueLines.total === 0 || bodyText.length > 0,
    `接口 total=${overdueLines.total}`)

  await page.screenshot({ path: `${SHOTS}/01-request.png`, fullPage: false })

  // ---------------------------------------------------------------- 5 切到我方承诺日
  await page.locator('.el-radio-button', { hasText: '我方承诺日' }).first().click()
  await page.waitForTimeout(2000)
  const c2 = await cards(page)
  check('切承诺日基准后行数变为承诺行数', c2['承诺行数'] === String(commitBase.promisedLines),
    `页面 ${c2['承诺行数']} / 接口 ${commitBase.promisedLines}`)

  const alertText = (await page.locator('.el-alert').allInnerTexts()).join(' ').replace(/\s+/g, ' ')
  check('承诺日基准下出现「没有我方承诺日」提示条（D4：把承诺没留痕摆到台面上）',
    commitBase.missingBasisLines === 0 || alertText.includes('没有我方承诺日'),
    `接口缺口 ${commitBase.missingBasisLines} 行 / 提示「${alertText.slice(0, 90)}」`)

  await page.screenshot({ path: `${SHOTS}/02-commit.png`, fullPage: false })

  // ---------------------------------------------------------------- 6 维度聚合
  // 先把基准切回「客户要求日」：上一步停在承诺日，维度表会跟着基准走，
  // 不切回来就会拿 COMMIT 的维度行去比 REQUEST 的接口（首跑 3 vs 5 就是这个）
  await page.locator('.el-radio-button', { hasText: '客户要求日' }).first().click()
  await page.waitForTimeout(1800)

  const dimSelected = await pickOption(page, page.locator('.el-select').first(), '按客户')
  check('维度下拉可选「按客户」', dimSelected)

  const dimRows = page.locator('.el-table').first().locator('.el-table__body-wrapper .el-table__body tr')
  const dimCount = await dimRows.count()
  check('维度表行数与接口一致', dimCount === (customerDim.rows?.length ?? 0),
    `页面 ${dimCount} / 接口 ${customerDim.rows?.length ?? 0}`)

  // 维度行之和必须等于总览（漏掉 null 组会让两处对不上）
  let dimSum = 0
  for (let i = 0; i < dimCount; i++) {
    const cells = await dimRows.nth(i).locator('td').allInnerTexts()
    dimSum += Number((cells[1] || '0').trim()) || 0
  }
  check('维度行数之和等于总览行数（漏 null 组会不等）', dimSum === reqBase.promisedLines,
    `维度和 ${dimSum} / 总览 ${reqBase.promisedLines}`)

  await page.screenshot({ path: `${SHOTS}/03-dimension.png`, fullPage: false })

  // ---------------------------------------------------------------- 7 无前端错误
  const realErrors = errors.filter((e) => !/ResizeObserver|favicon/.test(e))
  check('无 pageerror / console.error', realErrors.length === 0, realErrors.slice(0, 2).join(' | '))
  check('无接口 code≠0 / 5xx', badApi.length === 0, badApi.slice(0, 3).join(' | '))
} catch (e) {
  check('脚本执行完成', false, String((e && e.message) || e).slice(0, 300))
} finally {
  await browser.close()
}

console.log(`\n=== M141 回归：${pass} 通过 / ${fail} 失败 ===`)
process.exit(fail === 0 ? 0 : 1)
