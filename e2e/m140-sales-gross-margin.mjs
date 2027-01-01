import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

// M140 浏览器回归：销售毛利分析
// 设计：yichen-erp/docs/sales-gross-margin-design.md
//
// 覆盖：侧栏有「销售毛利」入口（坑 49 第二处，M43 踩过）→ 顶部口径说明不可关闭（D8）→
//       四个汇总卡与接口数字一致 → 8 列表头齐全、无列被挤出（坑 43/59）→
//       负毛利行标红 → 切物料维度（7 行、首行 SN-TEST-01）→
//       **切价格来源维度必须 0 错误且出现「未记录」**（真机曾因 Map.of 的 get(null) 抛 NPE 返回 10005，
//       这个维度是本里程碑唯一被真机抓到的缺陷，断言不能删）→ 业务员维度出现「未分派」提示条 →
//       关键字让表格与合计一起收窄（坑 64，与坑 41 刻意相反）→ 无 pageerror / 无 code≠0
//
// 前置：后端 18080（含 M140）、前端 5173 dev 在跑。本脚本不造数（毛利表是只读报表，真机已有数据可用），
//       断言以「同一时刻接口返回」为基准，因此不受其它脚本造数影响。
// 跑法：仓库根执行 node e2e/m140-sales-gross-margin.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/report/sales-gross-margin'
const API = 'http://127.0.0.1:18080/api/v1'
const SHOTS = 'e2e/m140'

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

/** 直接打接口取基准（页面必须与它一致） */
async function api(dimension, keyword) {
  const qs = new URLSearchParams({ dimension })
  if (keyword) qs.set('keyword', keyword)
  const res = await fetch(`${API}/reports/sales-gross-margin?${qs}`, {
    headers: { Authorization: `Bearer ${token}` }
  })
  const body = await res.json()
  if (body.code !== 0) throw new Error(`接口 ${dimension} 返回 code=${body.code} ${body.message}`)
  return body.data
}

/** 与前端 utils/format 的 money 同口径：千分位 + 两位小数 */
const money = (v) => new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(Number(v ?? 0))
const rateText = (v) => (v == null ? '—' : `${Number(v).toFixed(2)}%`)

/** 读四个汇总卡（label → value 文本） */
async function cards(page) {
  const out = {}
  const items = page.locator('.metric-card')
  const cnt = await items.count()
  for (let i = 0; i < cnt; i++) {
    const item = items.nth(i)
    out[(await item.locator('.label').innerText()).trim()] = (await item.locator('.value').innerText()).trim()
  }
  return out
}

/** 表体行文本（每行压成一行，便于比对） */
async function bodyRows(page) {
  const rows = page.locator('.margin-table .el-table__body-wrapper .el-table__body tr')
  const out = []
  const cnt = await rows.count()
  for (let i = 0; i < cnt; i++) out.push((await rows.nth(i).innerText()).replace(/\s+/g, ' ').trim())
  return out
}

/** 选下拉项：必须挑「可见的那个 popper」（坑 33，页面上会挂着历史下拉） */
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
      await page.waitForTimeout(1200)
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
  const baseCustomer = await api('CUSTOMER')

  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate((t) => localStorage.setItem('token', t), token)
  await page.evaluate(() => localStorage.setItem('realName', 'admin'))

  // ---------------------------------------------------------------- 1 侧栏入口（坑 49）
  await page.goto(BASE + '/', { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1600)
  const sideMenu = page.locator('.side-menu')
  const sidebarText = (await sideMenu.count()) ? (await sideMenu.first().innerText()).replace(/\s+/g, ' ') : ''
  check('侧栏有「销售毛利」入口（坑 49：router 与 Index.vue 手写 menus 两处都要改）',
    sidebarText.includes('销售毛利'), sidebarText.slice(0, 160))

  // ---------------------------------------------------------------- 2 进页面
  await page.goto(BASE + ROUTE, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(2200)
  await page.locator('.metric-card').first().waitFor({ state: 'visible', timeout: 10000 })

  const noteText = (await page.locator('.scope-note').first().innerText()).replace(/\s+/g, ' ')
  check('顶部口径说明固定展示、写明不含期末成本调整（D8）',
    noteText.includes('不含期末成本差异分摊') && noteText.includes('不互相校验'), noteText.slice(0, 120))
  const closeBtn = await page.locator('.scope-note .el-alert__close-btn').count()
  check('口径说明没有关闭按钮（D8：不是可关的提示）', closeBtn === 0, `close-btn=${closeBtn}`)

  // ---------------------------------------------------------------- 3 汇总卡与接口一致
  let card = await cards(page)
  check('默认近 90 天：收入卡与接口一致', card['收入'] === money(baseCustomer.totalRevenue),
    `页面 ${card['收入']} / 接口 ${money(baseCustomer.totalRevenue)}`)
  check('成本卡与接口一致', card['成本'] === money(baseCustomer.totalCost),
    `页面 ${card['成本']} / 接口 ${money(baseCustomer.totalCost)}`)
  check('毛利额卡与接口一致', card['毛利额'] === money(baseCustomer.totalGrossAmount),
    `页面 ${card['毛利额']} / 接口 ${money(baseCustomer.totalGrossAmount)}`)
  check('毛利率卡与接口一致', card['毛利率'] === rateText(baseCustomer.totalGrossMarginRate),
    `页面 ${card['毛利率']} / 接口 ${rateText(baseCustomer.totalGrossMarginRate)}`)
  check('缺成本黄条不出现（真机当期缺成本 0 行）', (await page.locator('.el-alert--warning').count()) === 0)

  // ---------------------------------------------------------------- 4 表格结构
  const heads = []
  const th = page.locator('.margin-table .el-table__header th .cell')
  for (let i = 0; i < await th.count(); i++) heads.push((await th.nth(i).innerText()).trim())
  const wantHeads = ['客户', '行数', '数量', '收入', '成本', '毛利额', '毛利率', '缺成本']
  check('表头 8 列齐全（客户/行数/数量/收入/成本/毛利额/毛利率/缺成本）',
    wantHeads.every((h) => heads.includes(h)), heads.join('/'))
  // 定宽合计 934px + 首列 240px，表体约 1125px：最后一列「缺成本」必须可见（坑 43/59）
  const lastHead = page.locator('.margin-table .el-table__header th').last()
  const lastBox = await lastHead.boundingBox()
  const tableBox = await page.locator('.margin-table').boundingBox()
  check('最后一列「缺成本」没有被挤出可视区（坑 43/59）',
    !!lastBox && !!tableBox && lastBox.x + lastBox.width <= tableBox.x + tableBox.width + 1,
    `表 ${Math.round(tableBox.x + tableBox.width)} / 末列右缘 ${Math.round(lastBox.x + lastBox.width)}`)

  let rows = await bodyRows(page)
  check('客户维度行数与接口一致', rows.length === baseCustomer.rows.length,
    `页面 ${rows.length} / 接口 ${baseCustomer.rows.length}`)

  // 负毛利行必须标红（CUS-RL 是真机真实数据：收入 160、成本 2000）
  // 判据用「与其它行颜色不同」而不是写死某个 rgb：主题可换肤，写死色值一换肤就假失败
  const negRow = page.locator('.margin-table .el-table__body tr', { hasText: 'CUS-RL' }).first()
  if (await negRow.count()) {
    const negCell = negRow.locator('.negative').first()
    const posRow = page.locator('.margin-table .el-table__body tr', { hasText: 'CUS-AN' }).first()
    const posCell = posRow.locator('td').nth(5).locator('span').first()
    const negColor = (await negCell.count()) ? await negCell.evaluate((el) => getComputedStyle(el).color) : ''
    const posColor = (await posCell.count()) ? await posCell.evaluate((el) => getComputedStyle(el).color) : ''
    check('负毛利行的毛利额标红（D10：负毛利真实存在，只标色不告警）',
      negColor !== '' && negColor !== posColor, `负 ${negColor} / 正 ${posColor}`)
  } else {
    check('负毛利行 CUS-RL 存在（真机基线数据）', false, '未找到 CUS-RL 行')
  }

  // ---------------------------------------------------------------- 5 维度切换：物料
  const dimSelect = page.locator('.toolbar .el-select').first()
  const baseMaterial = await api('MATERIAL')
  const okDim = await pickOption(page, dimSelect, '按物料')
  check('维度可切到「按物料」', okDim)
  rows = await bodyRows(page)
  const firstHead = (await page.locator('.margin-table .el-table__header th .cell').first().innerText()).trim()
  check('切物料后首列表头变成「物料」', firstHead === '物料', firstHead)
  check('物料维度行数与接口一致', rows.length === baseMaterial.rows.length,
    `页面 ${rows.length} / 接口 ${baseMaterial.rows.length}`)
  check('物料维度首行是毛利额最高的 SN-TEST-01',
    rows[0]?.includes('SN-TEST-01'), rows[0]?.slice(0, 80))

  // ---------------------------------------------------------------- 6 维度切换：价格来源（真机 NPE 回归点）
  const basePrice = await api('PRICE_SOURCE')
  const okPrice = await pickOption(page, dimSelect, '按价格来源')
  check('维度可切到「按价格来源」', okPrice)
  rows = await bodyRows(page)
  check('价格来源维度不报错、有数据（真机曾因 Map.of.get(null) 抛 NPE 返回 10005）',
    rows.length === basePrice.rows.length && rows.length > 0, `页面 ${rows.length} / 接口 ${basePrice.rows.length}`)
  check('历史行 price_source 为 NULL 时显示「未记录」而不是空白或报错',
    rows.some((r) => r.includes('未记录')), rows.map((r) => r.split(' ')[0]).join('/'))
  check('价格来源维度毛利率与接口一致（页面不是只显示 —）',
    (await cards(page))['毛利率'] === rateText(basePrice.totalGrossMarginRate),
    `${(await cards(page))['毛利率']} / ${rateText(basePrice.totalGrossMarginRate)}`)
  await page.screenshot({ path: `${SHOTS}/01-price-source.png`, fullPage: true }).catch(() => {})

  // ---------------------------------------------------------------- 7 维度切换：业务员 + 未分派提示
  const baseSalesman = await api('SALESMAN')
  const okSalesman = await pickOption(page, dimSelect, '按业务员')
  check('维度可切到「按业务员」', okSalesman)
  const unassignedAlert = page.locator('.el-alert--info', { hasText: '业务员未分派' })
  check('业务员维度出现「未分派」提示条（D5：NULL 单列不硬塞给谁）',
    baseSalesman.unassignedLines > 0 ? (await unassignedAlert.count()) > 0 : true,
    `unassignedLines=${baseSalesman.unassignedLines}`)
  rows = await bodyRows(page)
  check('业务员维度未分派行写明「未分派」（不是只显示一个 —，用户分不清是没人还是没数据）',
    rows.some((r) => r.includes('未分派')), rows[0]?.slice(0, 80))
  await page.screenshot({ path: `${SHOTS}/02-salesman.png`, fullPage: true }).catch(() => {})

  // ---------------------------------------------------------------- 8 关键字收窄：表格与合计一起变（坑 64）
  await pickOption(page, dimSelect, '按客户')
  const baseE2E = await api('CUSTOMER', 'E2E')
  const kwInput = page.locator('.toolbar .el-input input').first()
  await kwInput.fill('E2E')
  await page.getByRole('button', { name: '查询' }).first().click()
  await page.waitForTimeout(1600)
  rows = await bodyRows(page)
  card = await cards(page)
  check('关键字 E2E 后表格只剩 1 行', rows.length === 1, `页面 ${rows.length} 行`)
  check('合计跟着收窄（坑 64：本表不与总账对账，合计只答「现在看到的这批赚多少」）',
    card['收入'] === money(baseE2E.totalRevenue), `页面 ${card['收入']} / 接口 ${money(baseE2E.totalRevenue)}`)
  check('收窄后合计不等于全量（说明合计确实随筛选走）',
    money(baseE2E.totalRevenue) !== money(baseCustomer.totalRevenue),
    `${money(baseE2E.totalRevenue)} vs 全量 ${money(baseCustomer.totalRevenue)}`)
  const foot = (await page.locator('.table-foot').innerText()).replace(/\s+/g, ' ')
  check('表尾写明关键字同时收窄表格与合计（口径文案与后端行为一致）',
    foot.includes('同时收窄表格与上方合计'), foot.slice(0, 120))
  await page.screenshot({ path: `${SHOTS}/03-keyword.png`, fullPage: true }).catch(() => {})

  // ---------------------------------------------------------------- 9 重置
  await page.getByRole('button', { name: '重置' }).first().click()
  await page.waitForTimeout(1600)
  rows = await bodyRows(page)
  check('重置回到客户维度全量', rows.length === baseCustomer.rows.length, `页面 ${rows.length}`)
  await page.screenshot({ path: `${SHOTS}/04-customer.png`, fullPage: true }).catch(() => {})

  // ---------------------------------------------------------------- 10 无 pageerror / 无失败响应
  check('无 pageerror / console.error（await 全带 catch，坑 242）', errors.length === 0, errors.slice(0, 3).join(' | '))
  check('无 5xx、无 code≠0 响应', badApi.length === 0, badApi.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + String((e && e.message) || e).slice(0, 400))
} finally {
  await ctx.close()
  await browser.close()
  console.log(`\n== M140 e2e: ${pass} 通过 / ${fail} 失败 ==`)
  process.exit(fail === 0 ? 0 : 1)
}
