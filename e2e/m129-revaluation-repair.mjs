import { chromium } from 'playwright-core'

// M129 浏览器回归：重估两侧对照面板（补账做完之后应该是「两侧已平」）
// 设计：yichen-erp/docs/revaluation-repair-design.md §6
//
// 覆盖：结转预演会顺带拉对照 → 面板三数（单应记 / 流水已落 / 凭证 5002）与接口逐一相等 →
//       三个残差为 0、identityHolds=true、三类缺口全 0 → 面板出现「两侧已平」绿标且没有补账按钮 →
//       M128 闸门 blockingAmount=0 / clean=true、REVALUATION_VOUCHER_GAP 归零
//
// 前置：后端 18080 为含 M129 端点的版本（补账已执行完），前端 5173 dev server 在跑。
// 跑法：仓库根执行 node e2e/m129-revaluation-repair.mjs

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
const num = (v) => Number(v ?? 0)
const near = (a, b, eps = 0.01) => Math.abs(num(a) - num(b)) <= eps
const fmt = (v) => num(v).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || '')))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  if (!u.includes('/revaluation/') && !u.includes('/variance-close')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api/v1')[1]} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 忽略 */ }
})

try {
  // ---------------------------------------------------------------- 登录
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await Promise.all([
    page.waitForResponse(r => r.url().includes('/auth/login'), { timeout: 20000 }).catch(() => null),
    page.getByRole('button', { name: /登\s*录/ }).click()
  ])
  await page.waitForTimeout(1500)

  // ---------------------------------------------------------------- 1. 切期间点预演（顺带拉对照）
  lastStep = 'open-page'
  await page.goto(BASE + ROUTE, { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const periodInput = page.locator('.el-date-editor input').first()
  await periodInput.fill(PERIOD)
  await page.keyboard.press('Enter')
  await page.waitForTimeout(600)

  let reconcileResp = null
  page.on('response', r => { if (r.url().includes('/revaluation/reconcile')) reconcileResp = r })
  const [preview] = await Promise.all([
    page.waitForResponse(r => r.url().includes('/variance-close/preview'), { timeout: 30000 }).catch(() => null),
    page.getByRole('button', { name: /结转预演/ }).click()
  ])
  check('结转预演接口已返回', !!preview, preview ? String(preview.status()) : '无响应')
  await page.waitForTimeout(1200)
  check('预演顺带拉了重估对照接口', !!reconcileResp, reconcileResp ? String(reconcileResp.status()) : '未发出')

  const rv = (reconcileResp ? await reconcileResp.json() : {})?.data || {}
  const pv = (preview ? await preview.json() : {})?.data || {}
  const bd = pv.balanceBreakdown || {}

  // ---------------------------------------------------------------- 2. 接口侧：两侧残差为 0、三类缺口清零
  check('接口 identityHolds = true', rv.identityHolds === true, `identityHolds=${rv.identityHolds}`)
  check('流水侧残差为 0', near(rv.flowResidual, 0), `flowResidual=${rv.flowResidual}`)
  check('凭证侧残差为 0', near(rv.voucherResidual, 0), `voucherResidual=${rv.voucherResidual}`)
  check('单应记 = 流水已落 = 凭证 5002',
    near(rv.expectedAmount, rv.flowAmount) && near(rv.expectedAmount, rv.voucherAmount),
    `单应记 ${fmt(rv.expectedAmount)} / 流水 ${fmt(rv.flowAmount)} / 凭证 ${fmt(rv.voucherAmount)}`)
  const buckets = ['missingRealizedFlows', 'missingVouchers', 'wrongCounterSubject']
  for (const b of buckets) {
    const x = rv[b] || {}
    check(`缺口 ${b} 已清零`, num(x.docCount) === 0 && near(x.amount, 0), `${x.docCount} 张 / ${x.amount}`)
  }
  check('repairable = false（没缺口可补）', rv.repairable === false, `repairable=${rv.repairable}`)
  check('明细行为空', (rv.rows || []).length === 0, `rows=${(rv.rows || []).length}`)
  check('接口消息是「两侧已平」', String(rv.message || '').startsWith('两侧已平'), rv.message)

  // ---------------------------------------------------------------- 3. 界面侧：面板三数与接口逐一相等
  lastStep = 'rv-panel'
  const panel = page.locator('.rv-panel')
  check('.rv-panel 已渲染', (await panel.count()) === 1)
  const headText = (await panel.locator('.rv-head').innerText()).replace(/\s+/g, ' ')
  check('表头三数都出现', ['单应记', '流水已落', '凭证 5002'].every(k => headText.includes(k)), headText)
  for (const v of [rv.expectedAmount, rv.flowAmount, rv.voucherAmount]) {
    check(`表头含金额 ${fmt(v)}`, headText.includes(fmt(v)), headText)
  }
  const okFlag = panel.locator('.rv-flag.ok')
  check('绿标「两侧已平」在场', (await okFlag.count()) === 1
    && (await okFlag.innerText()).includes('两侧已平'), await okFlag.first().innerText().catch(() => '无'))
  check('红标「可补」不在场', (await panel.locator('.rv-flag.bad').count()) === 0)
  check('补账按钮已隐藏（没缺口时不该出现）', (await panel.locator('.rv-actions').count()) === 0)
  const noteText = (await panel.locator('.rv-note').innerText()).replace(/\s+/g, ' ')
  check('说明文字与接口 message 一致', noteText.includes(String(rv.message || '').slice(0, 20)), noteText)

  // ---------------------------------------------------------------- 4. M128 闸门：补账后不再拦月结
  check('闸门 blockingAmount = 0', near(bd.blockingAmount, 0), `blocking=${bd.blockingAmount}`)
  check('闸门 clean = true', bd.clean === true, `clean=${bd.clean}`)
  check('闸门 unexplainedAmount = 0', near(bd.unexplainedAmount, 0), `unexplained=${bd.unexplainedAmount}`)
  check('待清理 = 账面 − 理想',
    near(num(bd.balance) - num(bd.idealBalance), bd.contaminatedAmount),
    `账面 ${bd.balance} / 理想 ${bd.idealBalance} / 待清理 ${bd.contaminatedAmount}`)
  const gapItem = (bd.items || []).find(i => i.code === 'REVALUATION_VOUCHER_GAP') || {}
  check('REVALUATION_VOUCHER_GAP 归零', near(gapItem.amount, 0), `amount=${gapItem.amount}`)
  const splitItem = (bd.items || []).find(i => i.code === 'SPLIT_ESTIMATE_DIFF') || {}
  check('SPLIT_ESTIMATE_DIFF 仍标「结转时一并摊」', splitItem.severity === 'ABSORBED',
    `${splitItem.amount} / ${splitItem.severity}`)

  // ---------------------------------------------------------------- 5. 截图
  lastStep = 'shot'
  await panel.scrollIntoViewIfNeeded()
  await page.waitForTimeout(300)
  await page.screenshot({ path: 'e2e/m129-01-reconcile.png', fullPage: false })
  console.log('截图：e2e/m129-01-reconcile.png')
} catch (e) {
  errors.push(`fatal[${lastStep}]: ` + (e?.stack || e?.message || e))
} finally {
  await browser.close()
}

console.log('')
if (errors.length) {
  console.log(`异常 ${errors.length} 条：`)
  for (const e of errors.slice(0, 12)) console.log('  ' + e)
}
console.log(`断言：OK ${pass} / FAIL ${fail}；异常 ${errors.length}`)
process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
