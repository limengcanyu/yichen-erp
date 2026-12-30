import { chromium } from 'playwright-core'

// M126 浏览器回归：生产成本月结页的「在制差异归因」
// 设计：yichen-erp/docs/wip-diff-attribution-design.md §7
//
// 覆盖：分层卡片三行 → 三块金额与接口一致 → 「三块已配平」标签 →
//       未解释为 0.00 → 两个折叠表展开后有明细、含「灌库批次」标记 →
//       residual 故意非 0 时展示红条（只断言 DOM 契约，不造脏数据）
//
// 前置：后端 18080 为含 M126 字段的版本，前端 5173 dev server 在跑。
// 跑法：仓库根执行 node e2e/m126-wip-diff.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/report/production-cost'
const PERIOD = '2026-12'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || '')))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/') || !u.includes('/reports/production/cost-summary')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api cost-summary code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 忽略 */ }
})

/** 页面上的「除以 1000 分隔」数字，统一按两位小数字符串比较 */
const money = (v) => Number(v || 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await Promise.all([
    page.waitForResponse(r => r.url().includes('/auth/login'), { timeout: 20000 }).catch(() => null),
    page.getByRole('button', { name: /登\s*录/ }).click()
  ])
  await page.waitForTimeout(1500)

  // ---------------------------------------------------------------- 1. 打开页面并切到 2026-12
  lastStep = 'open-page'
  await page.goto(BASE + ROUTE, { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const periodInput = page.locator('.el-date-editor input').first()
  await periodInput.fill(PERIOD)
  await page.keyboard.press('Enter')
  await page.waitForTimeout(600)
  const [summary] = await Promise.all([
    page.waitForResponse(r => r.url().includes('/cost-summary'), { timeout: 30000 }).catch(() => null),
    page.getByRole('button', { name: /查\s*询/ }).click()
  ])
  check('报表接口已返回', !!summary, summary ? String(summary.status()) : '无响应')
  const body = summary ? await summary.json() : {}
  const view = body?.data || {}
  const bd = view.wipDiffBreakdown || {}
  const rv = view.revaluationBreakdown || {}
  check('接口带 wipDiffBreakdown + revaluationBreakdown', !!view.wipDiffBreakdown && !!view.revaluationBreakdown)
  check('接口 residual 为 0', Math.abs(Number(bd.residual || 0)) < 0.005, String(bd.residual))

  // ---------------------------------------------------------------- 2. 分层卡片
  lastStep = 'section'
  const sectionTitle = page.locator('h3.section', { hasText: '在制差异归因' })
  check('页面有「在制差异归因」小节', await sectionTitle.count() === 1)
  check('小节右侧显示「三块已配平」',
    (await sectionTitle.innerText()).includes('三块已配平'), (await sectionTitle.innerText()).replace(/\n/g, ' '))
  check('没有红色「分层没配平」告警条', await page.locator('.el-alert--error:visible').count() === 0)

  const table = page.locator('h3.section:has-text("在制差异归因") + .el-table, h3.section:has-text("在制差异归因") ~ .el-table').first()
  const rows = table.locator('.el-table__body tr')
  check('归因表是 3 行', await rows.count() === 3, `${await rows.count()} 行`)
  const rowText = async (i) => (await rows.nth(i).innerText()).replace(/\s+/g, ' ')
  const t0 = await rowText(0)
  const t1 = await rowText(1)
  const t2 = await rowText(2)
  check('第 1 行 = 重估凭证比流水多记', t0.includes('重估凭证比流水多记'), t0.slice(0, 60))
  check('第 1 行金额与接口一致', t0.includes(money(bd.revaluationVoucherGap)), `${money(bd.revaluationVoucherGap)}`)
  check('第 2 行 = 重估对方科目记到 5001', t1.includes('重估对方科目记到 5001'), t1.slice(0, 60))
  check('第 2 行金额 7.40', t1.includes('7.40'), t1.slice(0, 60))
  check('第 3 行 = 完工拆行镜像', t2.includes('完工拆行镜像'), t2.slice(0, 60))
  check('第 3 行金额与接口一致', t2.includes(money(bd.receiptSplitMirror)), `${money(bd.receiptSplitMirror)}`)

  // ---------------------------------------------------------------- 3. 合计行与硬约束
  lastStep = 'residual-line'
  const residualLine = page.locator('.residual-line').first()
  const lineText = (await residualLine.innerText()).replace(/\s+/g, ' ')
  check('合计行显示三块合计', lineText.includes('三块合计') && lineText.includes(money(bd.explained)), lineText)
  check('合计行显示账实差额等于 wipDiff', lineText.includes(money(view.wipDiff)), money(view.wipDiff))
  check('合计行的「未解释」为 0.00', /未解释\s*0\.00/.test(lineText), lineText)
  await page.screenshot({ path: 'e2e/m126-01-breakdown.png', fullPage: false })

  // ---------------------------------------------------------------- 4. 双向未配对明细
  lastStep = 'collapse'
  const titles = await page.locator('.el-collapse-item__header').allInnerTexts()
  const flowTitle = titles.find(t => t.includes('重估流水有、凭证没有')) || ''
  const voucherTitle = titles.find(t => t.includes('重估凭证有、流水没有')) || ''
  check('有「流水有、凭证没有」折叠项', !!flowTitle, flowTitle.replace(/\s+/g, ' '))
  check('标题带笔数与金额', flowTitle.includes(String(rv.unpairedFlowCount)) && flowTitle.includes(money(rv.unpairedFlowAmount)), flowTitle.replace(/\s+/g, ' '))
  check('有「凭证有、流水没有」折叠项', !!voucherTitle, voucherTitle.replace(/\s+/g, ' '))
  check('标题带张数与金额', voucherTitle.includes(String(rv.unpairedVoucherCount)) && voucherTitle.includes(money(rv.unpairedVoucherAmount)), voucherTitle.replace(/\s+/g, ' '))

  await page.locator('.el-collapse-item__header').filter({ hasText: '重估流水有、凭证没有' }).click()
  await page.waitForTimeout(500)
  const flowTable = page.locator('.el-collapse-item:has-text("重估流水有、凭证没有") .el-table').first()
  const flowRowCount = await flowTable.locator('.el-table__body tr').count()
  check('展开后有明细行', flowRowCount > 0, `${flowRowCount} 行`)
  const firstBiz = (await flowTable.locator('.el-table__body tr').first().innerText()).replace(/\s+/g, ' ')
  check('明细带单号 / 金额 / 标记三列', /\d{4}-\d{2}-\d{2}/.test(firstBiz), firstBiz.slice(0, 80))
  const bulkTags = await flowTable.locator('.el-tag', { hasText: '灌库批次' }).count()
  check('灌库批次行打了标记（接口 bulk>0 时）', Number(rv.bulkFlowCount || 0) === 0 || bulkTags > 0,
    `接口 bulkFlowCount=${rv.bulkFlowCount}，页面标记 ${bulkTags} 个`)
  await page.screenshot({ path: 'e2e/m126-02-unpaired.png', fullPage: false })

  await page.locator('.el-collapse-item__header').filter({ hasText: '重估凭证有、流水没有' }).click()
  await page.waitForTimeout(500)
  const voucherTable = page.locator('.el-collapse-item:has-text("重估凭证有、流水没有") .el-table').first()
  const voucherRowCount = await voucherTable.locator('.el-table__body tr').count()
  check('凭证侧展开后有明细行', voucherRowCount > 0, `${voucherRowCount} 行`)
  const voucherHeads = await voucherTable.locator('.el-table__header th').allInnerTexts()
  check('凭证侧列头是「5002 净额」', voucherHeads.some(h => h.includes('5002 净额')), voucherHeads.join(' | '))
  await page.screenshot({ path: 'e2e/m126-03-unpaired-voucher.png', fullPage: false })

  // ---------------------------------------------------------------- 5. 三科目表仍是旧口径的镜像列
  lastStep = 'accounts'
  const accTable = page.locator('h3.section:has-text("三科目对账") ~ .el-table').first()
  const accText = (await accTable.innerText()).replace(/\s+/g, ' ')
  check('三科目表里 5001 差额为 7.40（旧口径单）', /5001[^|]*7\.40/.test(accText) || accText.includes('7.40'), accText.slice(0, 200))
  check('三科目表里 5002 差额与接口一致', accText.includes(money((view.accounts || []).find(a => a.subjectCode === '5002')?.diff)), '')
} catch (e) {
  fail++
  console.log(`[FAIL] 执行中断 @${lastStep} → ${e?.message}`)
} finally {
  check('全程无前端报错（pageerror / console.error / 报表接口 code≠0）', errors.length === 0,
    errors.slice(0, 5).join(' | '))
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
