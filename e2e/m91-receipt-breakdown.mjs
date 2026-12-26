import { chromium } from 'playwright-core'

// M91 浏览器回归：完工入库分项回填后，生产成本页的「缺材料分项」异常项文案与数字
// 设计：yichen-erp/docs/receipt-breakdown-backfill-design.md §9
//
// 页面只做两件事：把异常项的 code / 金额 / 说明原样展示；文案里写清「M91 之后新完工不再出现」。
// 干净库口径由 ReceiptBreakdownBackfillTest 16 例 + ReceiptCostSplitTest 19 例守住，这里只管页面。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')
const num = s => Number(flat(s).replace(/[^\d.-]/g, ''))

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const anomalyTable = () => page.locator('.report-table').filter({ hasText: '代码' }).last()
const anomalyRows = () => anomalyTable().locator('.el-table__body-wrapper tbody tr')

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // 先拿接口真值，页面数字必须与它一致（不硬编码基线，数据变了脚本不会误报）
  lastStep = 'api-baseline'
  const api = await page.evaluate(async () => {
    const token = localStorage.getItem('token') || sessionStorage.getItem('token')
    const from = new Date(new Date().getFullYear(), 0, 1).toISOString().slice(0, 10)
    const to = new Date().toISOString().slice(0, 10)
    const r = await fetch(`/api/v1/reports/production/cost-summary?from=${from}&to=${to}`,
      { headers: { Authorization: 'Bearer ' + token } })
    return r.json()
  })
  check('接口返回成功', api.code === 0, 'code=' + api.code)
  const flow = api.data.periodFlow || {}
  const unsplit = (api.data.anomalies || []).find(a => a.code === 'RECEIPT_UNSPLIT')

  // ---------------------------------------------- 1. 打开生产成本页
  lastStep = 'open-page'
  await page.goto(BASE + '/report/production-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  check('页面渲染出成本流动表', await page.locator('.report-table').first().isVisible())
  await page.screenshot({ path: 'e2e/m91-01-production-cost.png', fullPage: true })

  // ---------------------------------------------- 2. 异常项：RECEIPT_UNSPLIT 存在且文案含 M91
  lastStep = 'anomaly-row'
  const rows = anomalyRows()
  const count = await rows.count()
  let target = null
  for (let i = 0; i < count; i++) {
    const text = await rows.nth(i).innerText()
    if (text.includes('RECEIPT_UNSPLIT')) { target = { text, i }; break }
  }
  check('异常表里有 RECEIPT_UNSPLIT 行', target !== null, `共 ${count} 行异常`)

  if (target) {
    check('说明里点明「M91 起重估会把分项回填」', flat(target.text).includes('M91起重估会把分项回填'),
      flat(target.text).slice(0, 90))
    check('说明里点明历史数据这一来源', flat(target.text).includes('M91之前的历史数据'))
    check('不再把根因写成「MES 未推送」', !flat(target.text).includes('MES未推送'))

    const cells = rows.nth(target.i).locator('td')
    const cellText = []
    const cellCount = await cells.count()
    for (let i = 0; i < cellCount; i++) cellText.push(flat(await cells.nth(i).innerText()))
    const amount = unsplit ? num(unsplit.amount ?? 0) : 0
    check('行内金额与接口一致', cellText.some(t => t.includes(String(amount.toFixed(2)))),
      `接口 ${amount.toFixed(2)} / 行 ${cellText.join('|').slice(0, 90)}`)
  }

  // ---------------------------------------------- 3. 完工入库口径：未拆笔数与接口一致
  lastStep = 'flow-numbers'
  const pageText = flat(await page.locator('body').innerText())
  check('本期完工入库笔数出现在页面', pageText.includes(String(flow.receiptCount)),
    `receiptCount=${flow.receiptCount}`)
  check('未拆笔数与接口一致', !unsplit || pageText.includes(String(flow.receiptUnsplitCount)),
    `receiptUnsplitCount=${flow.receiptUnsplitCount}`)
  // 页面金额带千分位（4,938.92），比对前先把逗号去掉
  const pageNoComma = pageText.replace(/,/g, '')
  check('本期完工金额出现在页面', pageNoComma.includes(num(flow.receiptAmount).toFixed(2)),
    `receiptAmount=${flow.receiptAmount}`)

  // ---------------------------------------------- 4. 拆行金额必须 ≤ 完工金额（口径自洽）
  check('拆行金额不超过完工金额',
    num(flow.receiptSplitAmount) <= num(flow.receiptAmount) + 0.001,
    `split=${flow.receiptSplitAmount} / total=${flow.receiptAmount}`)
  // 报表口径：材料列含「未拆行的整额」（它只能当材料），所以恒等式是「材料 + 工费 = 完工总额」，
  // 不是「材料 + 工费 = 拆行金额」——后者只在每一笔都带分项时才成立
  check('材料 + 工费 = 完工总额',
    Math.abs(num(flow.receiptMaterialAmount) + num(flow.receiptFeeAmount) - num(flow.receiptAmount)) < 0.02,
    `${flow.receiptMaterialAmount}+${flow.receiptFeeAmount} vs ${flow.receiptAmount}`)

  await page.screenshot({ path: 'e2e/m91-02-anomaly.png', fullPage: true })
} catch (e) {
  errors.push('fatal: ' + (e?.stack || e?.message || e))
} finally {
  await browser.close()
}

console.log(`\n== ${pass} passed, ${fail} failed ==`)
if (errors.length) {
  console.log('errors:')
  for (const e of errors) console.log('  - ' + e)
}
process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
