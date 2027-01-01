import { chromium } from 'playwright-core'
import { execSync } from 'node:child_process'

// M134 浏览器回归：缺口重记账的多行族（销售退货四行 / 委外收货三行），金额取自单据、对不上就拒绝
// 设计：yichen-erp/docs/stock-gap-rebook-multiline-design.md
//
// 覆盖：造一张 APPROVED 销售退货单 + 对应流水 → 页面点「一键重记账」→ 结果条带出凭证号 →
//       psql 复核凭证四行（1405/6401 成本回冲 + 6001/1122 收入冲减）→ 台账转「已修过」→
//       再造一张金额被改过的单据 → 点重记账应被拒绝且点出两个金额 → 清理后缺口归零 →
//       全程无 pageerror / console.error / 接口 code≠0
//
// 前置：后端 18080（含 M134）、前端 5173 dev server 在跑、本机 docker 有 yichen-postgres。
//       脚本自己造数、自己清理，可重复跑。跑法：仓库根执行 node e2e/m134-multiline-rebook.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/report/inventory-cost'
const AS_OF = '2026-12-31'
const DOC_OK = 'M134E-SR-1'
const DOC_BAD = 'M134E-SR-2'
// 注意：19 位雪花 id 必须写成字符串。JS 数字字面量超过 2^53 会被舍入成 9134000000000000000，
// 两条流水会撞成同一个 id 直接撞主键（AGENTS.md 坑 238）
const ID_OK = '990011'
const ID_BAD = '990012'
const TX_OK = '9134000000000000201'
const TX_BAD = '9134000000000000202'
const MATERIAL_ID = 2128703411397332993
const WAREHOUSE_ID = 1

const psql = (sql) => execSync(
  'docker exec -i yichen-postgres psql -U yichen -d yichen_erp -v ON_ERROR_STOP=1 -q -t -A',
  { stdio: 'pipe', input: sql }
).toString()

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
    psql(`DELETE FROM fin_voucher_line WHERE voucher_id IN (SELECT id FROM fin_voucher WHERE biz_id IN (${ID_OK}, ${ID_BAD}))`)
    psql(`DELETE FROM fin_voucher WHERE biz_id IN (${ID_OK}, ${ID_BAD})`)
    psql(`DELETE FROM inv_transaction WHERE id IN (${TX_OK}, ${TX_BAD})`)
    psql(`DELETE FROM sales_return WHERE id IN (${ID_OK}, ${ID_BAD})`)
    console.log('[clean] 造数已删（凭证/分录/流水/退货单）')
  } catch (e) {
    console.log('[clean] 造数清理失败：' + String(e.message || e).slice(0, 200))
  }
}

cleanup()
// 两张退货单：一张金额与流水一致（可补），一张被改成 999（必须拒绝）
psql(`INSERT INTO inv_transaction (id, tenant_id, version, material_id, warehouse_id, batch_no, trans_type, biz_type, biz_id, biz_no, quantity, cost_amount, balance_qty, deleted, trans_time, created_time)
VALUES (${TX_OK}, 1, 0, ${MATERIAL_ID}, ${WAREHOUSE_ID}, 'DEFAULT', 'SALE_RET', 'SALES_RETURN', ${ID_OK}, '${DOC_OK}', 10, 100, 0, FALSE, '2026-12-20 10:00:00', '2026-12-20 10:00:00'),
       (${TX_BAD}, 1, 0, ${MATERIAL_ID}, ${WAREHOUSE_ID}, 'DEFAULT', 'SALE_RET', 'SALES_RETURN', ${ID_BAD}, '${DOC_BAD}', 10, 100, 0, FALSE, '2026-12-22 10:00:00', '2026-12-22 10:00:00')`)
psql(`INSERT INTO sales_return (id, tenant_id, version, doc_no, status, customer_id, warehouse_id, delivery_id, return_date, total_qty, total_amount, total_cost, deleted, created_time, updated_time)
VALUES (${ID_OK}, 1, 0, '${DOC_OK}', 'APPROVED', 1, ${WAREHOUSE_ID}, 1, '2026-12-20', 10, 300, 100, FALSE, now(), now()),
       (${ID_BAD}, 1, 0, '${DOC_BAD}', 'APPROVED', 1, ${WAREHOUSE_ID}, 1, '2026-12-22', 10, 300, 999, FALSE, now(), now())`)
console.log(`[seed] 已造两张销售退货单：${DOC_OK}（cost 100 与流水一致）、${DOC_BAD}（cost 999 与流水 100 不符）`)

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || '')))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  if (!u.includes('/voucher-gap') && !u.includes('/stock-gap/')) return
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

  // ---------------------------------------------------------------- 1. 打开页面进缺口栏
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
  const okRow = (gap.rows || []).find(r => r.bizNo === DOC_OK)
  const badRow = (gap.rows || []).find(r => r.bizNo === DOC_BAD)
  check('台账出现两张造数单据且都可修', !!okRow && !!badRow
    && okRow.repairable === true && badRow.repairable === true,
    `ok=${okRow?.repairable} bad=${badRow?.repairable}`)
  check('族中文名是「销售退货」（不再显示族码）', okRow?.familyName === '销售退货', okRow?.familyName || '-')

  // ---------------------------------------------------------------- 2. 点一键重记账（两张一起点）
  lastStep = 'rebook'
  const bulk = page.getByRole('button', { name: /一键重记账/ })
  const bulkText = ((await bulk.first().innerText().catch(() => '')) || '').replace(/\s+/g, '')
  check('按钮文案带可修张数 ≥ 2', /[2-9]\s*张/.test(bulkText), bulkText)
  await bulk.first().click()
  await page.waitForTimeout(800)
  await page.locator('.el-message-box__btns .el-button--primary').click()
  await page.waitForTimeout(4000)

  const alert = page.locator('.el-drawer .el-alert').first()
  const alertText = ((await alert.innerText().catch(() => '')) || '').replace(/\s+/g, ' ')
  check('结果条带出新凭证号', /PZ\d{8}-\d{3}/.test(alertText), alertText.slice(0, 200))
  check('结果条说明按单据金额补多行', /按单据金额补多行/.test(alertText), alertText.slice(0, 240))
  check('结果条点出金额不一致（拒绝而不是错补）', /不一致/.test(alertText) && /999/.test(alertText),
    alertText.slice(0, 320))

  // ---------------------------------------------------------------- 3. psql 复核四行分录
  lastStep = 'verify-lines'
  const voucherNo = psql(`SELECT doc_no FROM fin_voucher WHERE biz_id = ${ID_OK} AND biz_no = '${DOC_OK}-REBOOK' LIMIT 1`).trim()
  check('数据库里有该单的重记账凭证', !!voucherNo, voucherNo || '-')
  const lines = psql(`SELECT subject_code || ':' || debit_amount || ':' || credit_amount FROM fin_voucher_line
    WHERE voucher_id = (SELECT id FROM fin_voucher WHERE doc_no = '${voucherNo}') ORDER BY id`).trim().split('\n').filter(Boolean)
  check('销售退货凭证是四行', lines.length === 4, lines.join(' | '))
  check('成本回冲 借1405/贷6401 各 100', lines.includes('1405:100.0000:0.0000') && lines.includes('6401:0.0000:100.0000'),
    lines.join(' | '))
  check('收入冲减 借6001/贷1122 各 300', lines.includes('6001:300.0000:0.0000') && lines.includes('1122:0.0000:300.0000'),
    lines.join(' | '))
  const voucherDate = psql(`SELECT voucher_date FROM fin_voucher WHERE doc_no = '${voucherNo}'`).trim()
  check('凭证日期是单据业务日期', voucherDate === '2026-12-20', voucherDate)
  check('金额不一致那张没有落凭证', psql(`SELECT count(*) FROM fin_voucher WHERE biz_id = ${ID_BAD}`).trim() === '0')

  // ---------------------------------------------------------------- 4. 台账转成「已修过、不可再修」
  lastStep = 'after'
  await page.waitForTimeout(1500)
  const after = (await api(`/reports/inventory/voucher-gap?asOf=${AS_OF}&limit=1000`))?.data || {}
  // 未关账时凭证落在业务日期（≤ asOf）→ 该行补完就转 MATCHED、不再进 rows。
  // （M133 的跨期场景不一样：凭证落到今天 > asOf，原截止日仍是 MISSING，那才靠 rebookedVoucherNo 收口）
  const afterRow = (after.rows || []).find(r => r.bizNo === DOC_OK)
  check('修平后该行从缺口台账消失', !afterRow, afterRow ? `status=${afterRow.status}` : '已不在 rows')
  check('该单确有重记账凭证（按 biz_type 幂等口径）',
    psql(`SELECT count(*) FROM fin_voucher WHERE biz_id = ${ID_OK} AND biz_type = 'SALES_RETURN'`).trim() === '1')

  // ---------------------------------------------------------------- 5. 清理并回查
  lastStep = 'clean'
  cleanup()
  const finalGap = (await api(`/reports/inventory/voucher-gap?asOf=${AS_OF}&limit=1000`))?.data || {}
  check('清理后账平', finalGap.reconciled === true, `gap=${finalGap.gapAmount} reconciled=${finalGap.reconciled}`)
  check('清理后台账没有造数单据', !(finalGap.rows || []).some(r => r.bizNo === DOC_OK || r.bizNo === DOC_BAD))

  // ---------------------------------------------------------------- 6. 无异常
  lastStep = 'done'
  check('全程无 JS / 接口异常', errors.length === 0, errors.slice(0, 3).join(' || '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + (e?.stack || e?.message || e))
  cleanup()
} finally {
  await browser.close()
}

console.log(`\n断言 ${pass + fail}：OK ${pass}，FAIL ${fail}，异常 ${errors.length}`)
process.exit(fail === 0 ? 0 : 1)
