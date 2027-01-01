import { chromium } from 'playwright-core'
import { execSync } from 'node:child_process'

// M133 浏览器回归：原期间已关账时，重记账跨期记入当期，结果条要说清「从哪来、到哪去」
// 设计：yichen-erp/docs/stock-gap-rebook-carry-forward-design.md
//
// 覆盖：造一张 2026-11 的缺口流水 → 关账 2026-11 → 页面点「一键重记账」→
//       结果条出现「跨期：原 2026-11 已关账 → 记入 2027-01」→ 台账该行带出凭证号且不再标可修 →
//       清理造数与期间后缺口归零 → 全程无 pageerror / console.error / 接口 code≠0
//
// 前置：后端 18080（含 M133 端点）、前端 5173 dev server 在跑、本机 docker 有 yichen-postgres。
//       脚本自己造数、自己清理，可重复跑。跑法：仓库根执行 node e2e/m133-carry-forward.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/report/inventory-cost'
const AS_OF = '2026-12-31'
const PERIOD = '2026-11'
const DOC_NO = 'M133E-1'
// 19 位 id 一律用字符串：JS 数字字面量超过 2^53 会被舍入成 …000，脚本写的 id 就不再是设计的 id（坑 238）
const BIZ_ID = '9133000000000000201'
const TX_ID = '9133000000000000201'
const MATERIAL_ID = '2128703411397332993'
const WAREHOUSE_ID = '1'

const psql = (sql) => execSync(
  'docker exec -i yichen-postgres psql -U yichen -d yichen_erp -v ON_ERROR_STOP=1 -q',
  { stdio: 'pipe', input: sql }
)

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const num = (v) => Number(v ?? 0)
const near = (a, b, eps = 0.01) => Math.abs(num(a) - num(b)) <= eps

// ---------------------------------------------------------------- 造数（脚本自清理）
const cleanup = () => {
  try {
    psql(`DELETE FROM fin_voucher_line WHERE voucher_id IN (SELECT id FROM fin_voucher WHERE biz_id IN (${BIZ_ID}, -${BIZ_ID}))`)
    psql(`DELETE FROM fin_voucher WHERE biz_id IN (${BIZ_ID}, -${BIZ_ID})`)
    psql(`DELETE FROM inv_transaction WHERE id = ${TX_ID}`)
    console.log('[clean] 造数已删（凭证/分录/流水）')
  } catch (e) {
    console.log('[clean] 造数清理失败：' + String(e.message || e).slice(0, 200))
  }
}

cleanup()
psql(`INSERT INTO inv_transaction (id, tenant_id, version, material_id, warehouse_id, batch_no, trans_type, biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, deleted, trans_time, created_time)
VALUES (${TX_ID}, 1, 0, ${MATERIAL_ID}, ${WAREHOUSE_ID}, 'DEFAULT', 'MES_OUT', 'MES_ISSUE', ${BIZ_ID}, '${DOC_NO}', -10, 30, 0, FALSE, '${PERIOD}-30 09:00:00', '${PERIOD}-30 09:00:00')`)
console.log(`[seed] 已造缺口流水 ${DOC_NO}（${PERIOD}-30，-10 × 30）`)

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || '')))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  if (!u.includes('/voucher-gap') && !u.includes('/stock-gap/') && !u.includes('/valuation')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api/v1')[1]} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 忽略非 JSON */ }
})

const api = (path, init) => page.evaluate(async ({ path, init }) => {
  const token = localStorage.getItem('token') || localStorage.getItem('erp_token') || ''
  const r = await fetch('/api/v1' + path, {
    ...init,
    headers: { 'Content-Type': 'application/json', ...(token ? { Authorization: 'Bearer ' + token } : {}) }
  })
  return await r.json()
}, { path, init })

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

  // ---------------------------------------------------------------- 1. 关账 2026-11（force 留痕）
  lastStep = 'close-period'
  const closeResp = await api(`/finance/periods/${PERIOD}/close`, {
    method: 'POST',
    body: JSON.stringify({ remark: 'M133 e2e：验证跨期重记账', force: true, forceReason: 'M133 e2e 造数：为验跨期故意留一张缺口后关账' })
  })
  check('关账 2026-11 成功（force 留痕）', closeResp?.code === 0 && closeResp?.data?.status === 'CLOSED',
    `code=${closeResp?.code} status=${closeResp?.data?.status} ${closeResp?.message || ''}`)

  // ---------------------------------------------------------------- 2. 打开页面进缺口栏
  lastStep = 'open-page'
  await page.goto(BASE + ROUTE, { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const gapBtn = page.getByRole('button', { name: /记账范围自检/ })
  check('页面有「记账范围自检」入口', await gapBtn.count() > 0)
  await gapBtn.first().click()
  await page.waitForTimeout(1500)
  await page.getByRole('tab', { name: '按单据' }).click()
  await page.waitForTimeout(1200)

  const gap = (await api(`/reports/inventory/voucher-gap?asOf=${AS_OF}&limit=1000`))?.data || {}
  const row = (gap.rows || []).find(r => r.bizNo === DOC_NO)
  check('台账里出现造数单据且可修', !!row && row.repairable === true,
    row ? `status=${row.status} repairable=${row.repairable}` : '台账里没这行')

  // ---------------------------------------------------------------- 3. 点一键重记账
  lastStep = 'rebook'
  const bulk = page.getByRole('button', { name: /一键重记账/ })
  const bulkText = ((await bulk.first().innerText().catch(() => '')) || '').replace(/\s+/g, '')
  check('按钮文案带可修张数 1', /1\s*张/.test(bulkText), bulkText)
  check('可修时按钮可点', !(await bulk.first().isDisabled().catch(() => true)))
  await bulk.first().click()
  await page.waitForTimeout(800)
  await page.locator('.el-message-box__btns .el-button--primary').click()
  await page.waitForTimeout(4000)

  const alert = page.locator('.el-drawer .el-alert').first()
  const alertText = ((await alert.innerText().catch(() => '')) || '').replace(/\s+/g, ' ')
  check('结果条出现并说明跨期张数', /其中\s*1\s*张因原期间已关账记入当期/.test(alertText), alertText.slice(0, 160))
  check('结果条明细标出跨期来去', /跨期：原\s*2026-11\s*已关账/.test(alertText) && /记入\s*2027-01/.test(alertText),
    alertText.slice(0, 220))
  check('结果条带出新凭证号', /PZ\d{8}-\d{3}/.test(alertText), alertText.slice(0, 220))

  // ---------------------------------------------------------------- 4. 台账转成「已修过、不可再修」
  lastStep = 'after'
  await page.waitForTimeout(1500)
  const after = (await api(`/reports/inventory/voucher-gap?asOf=${AS_OF}&limit=1000`))?.data || {}
  const afterRow = (after.rows || []).find(r => r.bizNo === DOC_NO)
  check('该行带出重记账凭证号', !!(afterRow && afterRow.rebookedVoucherNo), afterRow?.rebookedVoucherNo || '-')
  check('已修过的行不再标可修', afterRow?.repairable === false, `repairable=${afterRow?.repairable}`)

  // ---------------------------------------------------------------- 5. 清理并回查
  lastStep = 'clean'
  cleanup()
  const reopen = await api(`/finance/periods/${PERIOD}/reopen`, {
    method: 'POST',
    body: JSON.stringify({ reason: 'M133 e2e 完成：还原 2026-11 为未关账' })
  })
  check('反关账 2026-11 成功', reopen?.code === 0 && reopen?.data?.status === 'OPEN',
    `code=${reopen?.code} status=${reopen?.data?.status}`)
  const finalGap = (await api(`/reports/inventory/voucher-gap?asOf=${AS_OF}&limit=1000`))?.data || {}
  check('清理后缺口归零', near(finalGap.gapAmount, 0) && finalGap.reconciled === true,
    `gapAmount=${finalGap.gapAmount} reconciled=${finalGap.reconciled}`)
  check('清理后台账没有造数单据', !(finalGap.rows || []).some(r => r.bizNo === DOC_NO))

  // ---------------------------------------------------------------- 6. 无异常
  lastStep = 'done'
  check('全程无 JS / 接口异常', errors.length === 0, errors.slice(0, 3).join(' || '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + (e?.stack || e?.message || e))
  cleanup()
  try {
    console.log('[clean] 兜底反关账：' + JSON.stringify(await api(`/finance/periods/${PERIOD}/reopen`, {
      method: 'POST', body: JSON.stringify({ reason: 'M133 e2e 异常退出：兜底还原期间' })
    })))
  } catch { /* 尽力而为 */ }
} finally {
  await browser.close()
}

console.log(`\n断言 ${pass + fail}：OK ${pass}，FAIL ${fail}，异常 ${errors.length}`)
process.exit(fail === 0 ? 0 : 1)
