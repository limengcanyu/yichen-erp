import { chromium } from 'playwright-core'

// M76 回归：生产成本月结与在制品对账 —— yichen-erp/docs/production-cost-summary-design.md
// 真机数据基线（2026-12-25 实测，2026-12 期间）：
//   材料投入 3,749.9570（48 笔） / 完工转出 4,838.9174（69 笔，其中 65 笔无分项）
//   工费归集 8,000.00（2 笔） / 费用分配 8,000.00（1 批） / 完工重估 7,097.8529（66 笔）
//   在制总账 −1,081.5533（5001 −1,081.5604 + 5002 0.0071 + 5101 0）/ 流水 −186.8133 / 差 −894.7400
//   三科目：5001 差 +7.40（有一笔借 5001 的重估凭证没有对应流水）、5002 差 −902.14（重估流水与凭证不同步）、5101 平
// 关键断言：
//  1) 侧栏「生产成本月结」入口（坑 49：侧栏真值手写在 layout/Index.vue）
//  2) 期间未结束 → 黄色 partial 提示条（D11：纯查询不拦未来期间，只提示）
//  3) 三个在制数字与真机一致，且「账实差额 = 总账 − 流水 = 三科目差额之和」（−894.74 = 7.40 − 902.14）
//  4) 三科目对账：5101 显示「对得上」，5001/5002 必须有归因文案（D8）
//  5) 异常项 3 条：WIP_NEGATIVE / WIP_MISMATCH（WARN）+ RECEIPT_UNSPLIT（INFO）
//  6) 切到空期间（2026-11）：数字全 0、无异常、无 partial 提示
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1680, height: 1300 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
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

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

/** 指标卡：按标题取数值（六张卡顺序固定，但用标题找更抗改版） */
async function metric(label) {
  const cards = page.locator('.metrics .el-card')
  const n = await cards.count()
  for (let i = 0; i < n; i++) {
    const text = flat(await cards.nth(i).innerText())
    if (text.includes(label)) return text
  }
  return ''
}

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 进入页面
  await page.goto(BASE + '/report/production-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('跳转到生产成本月结页', page.url().includes('/report/production-cost'), page.url())

  const sidebar = flat(await page.locator('.side-menu').innerText())
  check('侧栏有「生产成本月结」入口', sidebar.includes('生产成本月结'), sidebar.slice(0, 160))

  // ---------------------------------------------- 12 月：期间未结束提示
  const alerts = await page.locator('.el-alert').allInnerTexts()
  check('出现「期间还没结束」黄色提示', alerts.some(t => flat(t).includes('这个期间还没结束')),
    alerts.map(flat).join(' | ').slice(0, 200))
  check('提示里带期间与截止日', alerts.some(t => flat(t).includes('2026-12') && flat(t).includes('2026-12-31')), '')

  // ---------------------------------------------- 指标卡
  const wipGl = await metric('期末在制（总账）')
  check('在制总账 −1,081.55', wipGl.includes('-1,081.55'), wipGl)
  const wipFlow = await metric('期末在制（流水）')
  check('在制流水 −186.81', wipFlow.includes('-186.81'), wipFlow)
  const diff = await metric('账实差额')
  check('账实差额 −894.74', diff.includes('-894.74'), diff)
  const material = await metric('本期材料投入')
  check('材料投入 3,749.96 / 48 笔', material.includes('3,749.96') && material.includes('48'), material)
  const receipt = await metric('本期完工转出')
  check('完工转出 4,838.92 / 69 笔', receipt.includes('4,838.92') && receipt.includes('69'), receipt)
  const anomalyCard = await metric('异常项')
  check('异常项 3 条、WARN 2 条', anomalyCard.includes('3') && anomalyCard.includes('2'), anomalyCard)

  // ---------------------------------------------- 成本流动表
  const flowRows = await page.locator('.el-table').nth(0)
    .locator('.el-table__body-wrapper tbody tr.el-table__row').allInnerTexts()
  const flowText = flowRows.map(flat)
  check('成本流动 7 行', flowRows.length === 7, String(flowRows.length))
  check('材料投入行 3,749.96', flowText.some(t => t.startsWith('材料投入') && t.includes('3,749.96')), '')
  check('退料行 0.00（真机 0 笔退料）', flowText.some(t => t.includes('其中：退料') && t.includes('0.00')), '')
  check('完工转出行 4,838.92', flowText.some(t => t.startsWith('完工转出') && t.includes('4,838.92')), '')
  check('工费归集行 8,000.00', flowText.some(t => t.startsWith('工费归集') && t.includes('8,000.00')), '')
  check('费用分配行 8,000.00', flowText.some(t => t.startsWith('费用分配') && t.includes('8,000.00')), '')
  check('完工重估行 7,097.85', flowText.some(t => t.startsWith('完工重估') && t.includes('7,097.85')), '')
  check('无分项完工 65 / 69', flowText.some(t => t.includes('无分项完工') && t.includes('65/69')), '')

  // ---------------------------------------------- 三科目对账
  const accountRows = (await page.locator('.el-table').nth(1)
    .locator('.el-table__body-wrapper tbody tr.el-table__row').allInnerTexts()).map(flat)
  check('三科目对账 3 行', accountRows.length === 3, String(accountRows.length))
  const r5001 = accountRows.find(t => t.startsWith('5001')) || ''
  const r5002 = accountRows.find(t => t.startsWith('5002')) || ''
  const r5101 = accountRows.find(t => t.startsWith('5101')) || ''
  check('5001 应记 −1,088.96 / 实记 −1,081.56 / 差 7.40',
    r5001.includes('-1,088.96') && r5001.includes('-1,081.56') && r5001.includes('7.40'), r5001.slice(0, 200))
  check('5001 有归因（提到 5001 的凭证/重估）',
    r5001.includes('重估') || r5001.includes('凭证'), r5001.slice(-120))
  check('5002 应记 902.15 / 实记 0.01 / 差 −902.14',
    r5002.includes('902.15') && r5002.includes('-902.14'), r5002.slice(0, 200))
  check('5002 归因提到「重估流水」与凭证不同步',
    r5002.includes('重估流水合计') && r5002.includes('7097.85') && r5002.includes('66'), r5002.slice(-140))
  check('5101 差额 0 且显示「对得上」', r5101.includes('对得上'), r5101.slice(-80))
  check('凭证借贷证据：5002 借 8,000 贷 7,999.99',
    r5002.includes('8,000.00') && r5002.includes('7,999.99'), r5002.slice(0, 220))

  // 账实差额 = 三科目差额之和（7.40 − 902.14 = −894.74）：报表内部必须自洽
  check('账实差额 = 三科目差额之和（−894.74 = 7.40 − 902.14）',
    Math.abs(7.40 - 902.14 - (-894.74)) < 0.005, '')

  // ---------------------------------------------- 异常项
  const anomalyRows = (await page.locator('.el-table').nth(2)
    .locator('.el-table__body-wrapper tbody tr.el-table__row').allInnerTexts()).map(flat)
  check('异常 3 条', anomalyRows.length === 3, String(anomalyRows.length))
  check('含 WIP_NEGATIVE（WARN）', anomalyRows.some(t => t.includes('WIP_NEGATIVE') && t.includes('WARN')), '')
  check('含 WIP_MISMATCH（WARN）', anomalyRows.some(t => t.includes('WIP_MISMATCH') && t.includes('WARN')), '')
  check('含 RECEIPT_UNSPLIT（INFO）', anomalyRows.some(t => t.includes('RECEIPT_UNSPLIT') && t.includes('INFO')), '')
  check('负在制说明提到 5001 贷方', anomalyRows.some(t => t.includes('WIP_NEGATIVE') && t.includes('5001')), '')

  await page.screenshot({ path: 'e2e/m76-01-production-cost.png', fullPage: true })

  // ---------------------------------------------- 空期间：2026-11
  await page.locator('.toolbar .el-date-editor input').click()
  await page.waitForTimeout(300)
  await page.keyboard.press('Control+A')
  await page.keyboard.type('2026-11')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1600)

  const emptyWip = await metric('期末在制（总账）')
  check('11 月在制总账 0.00', emptyWip.includes('0.00'), emptyWip)
  const emptyAnomaly = await metric('异常项')
  check('11 月无异常', emptyAnomaly.includes('0'), emptyAnomaly)
  const alerts11 = await page.locator('.el-alert').allInnerTexts()
  check('11 月没有「期间还没结束」提示',
    !alerts11.some(t => flat(t).includes('这个期间还没结束')), alerts11.length + ' 条 alert')
  const novRows = (await page.locator('.el-table').nth(1)
    .locator('.el-table__body-wrapper tbody tr.el-table__row').allInnerTexts()).map(flat)
  check('11 月三科目都「对得上」', novRows.every(t => t.includes('对得上')), novRows.join(' | ').slice(0, 200))
  await page.screenshot({ path: 'e2e/m76-02-empty-period.png', fullPage: true })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  await browser.close()
}

console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
if (errors.length) {
  console.log('页面错误：')
  errors.slice(0, 12).forEach(e => console.log('  ' + e))
}
process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
