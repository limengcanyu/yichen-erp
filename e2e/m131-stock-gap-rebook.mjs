import { chromium } from 'playwright-core'

// M131 浏览器回归：库存成本页「按单据」缺口栏的重记账入口
// 设计：yichen-erp/docs/stock-gap-rebook-design.md §4 D4
//
// 覆盖：缺口栏能渲染「一键重记账（N 张）」与明细表「重记账」列 →
//       真机 10 张已重记账完，所以 N 应为 0、按钮 disabled、没有「重记账」link 按钮 →
//       缺口合计与估值差异都是 0（reconciled=true）、没有 UNKEYED 之外的缺口行 →
//       全程无 pageerror / console.error / 接口 code≠0
//
// 前置：后端 18080 为含 M131 端点的版本，且 10 张缺口已重记账（真机已执行）；
//       前端 5173 dev server 在跑。跑法：仓库根执行 node e2e/m131-stock-gap-rebook.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/report/inventory-cost'
const AS_OF = '2026-12-31'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const num = (v) => Number(v ?? 0)
const near = (a, b, eps = 0.01) => Math.abs(num(a) - num(b)) <= eps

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
  check('切到「按单据」页签', await page.getByRole('tab', { name: '按单据', selected: true }).count() > 0)

  // ---------------------------------------------------------------- 2. 接口真值与页面一致
  lastStep = 'gap-api'
  const gapResp = await page.evaluate(async (asOf) => {
    const token = localStorage.getItem('token') || localStorage.getItem('erp_token') || ''
    const r = await fetch(`/api/v1/reports/inventory/voucher-gap?asOf=${asOf}&limit=1000`, {
      headers: token ? { Authorization: 'Bearer ' + token } : {}
    })
    return await r.json()
  }, AS_OF).catch(e => ({ code: -1, message: String(e) }))
  const gap = gapResp?.data || {}
  check('缺口接口可用', gapResp?.code === 0, `code=${gapResp?.code} ${gapResp?.message || ''}`)
  check('缺口合计已归零', near(gap.gapAmount, 0), `gapAmount=${gap.gapAmount}`)
  check('与估值差异一致（reconciled）', gap.reconciled === true, `bookedVariance=${gap.bookedVariance}`)
  check('没有金额型缺口行', (gap.rows || []).every(r => near(r.diff, 0)),
    JSON.stringify((gap.rows || []).map(r => `${r.status}:${r.bizNo}:${r.diff}`)))
  const repairable = (gap.rows || []).filter(r => r.repairable && !r.rebookedVoucherNo).length
  check('台账上已没有可重记账项', repairable === 0, `repairable=${repairable}`)

  // ---------------------------------------------------------------- 3. 页面按钮与列
  lastStep = 'ui-buttons'
  const bulk = page.getByRole('button', { name: /一键重记账/ })
  check('有「一键重记账」按钮', await bulk.count() > 0)
  const bulkText = (await bulk.first().innerText().catch(() => '')) || ''
  check('按钮文案带可修张数 0', /0\s*张/.test(bulkText.replace(/\s/g, '')), bulkText.replace(/\s+/g, ' '))
  check('可修为 0 时按钮禁用', await bulk.first().isDisabled().catch(() => false))
  const headers = await page.locator('.el-drawer .el-table__header th').allInnerTexts().catch(() => [])
  check('明细表有「重记账」列', headers.some(h => h.includes('重记账')), headers.join('|'))
  const rowLinks = await page.locator('.el-drawer .el-table__body a, .el-drawer .el-table__body button')
    .filter({ hasText: '重记账' }).count().catch(() => 0)
  check('无可修行时不出现「重记账」按钮', rowLinks === 0, `links=${rowLinks}`)
  const alertCount = await page.locator('.el-drawer .el-alert').count().catch(() => 0)
  check('未操作时不显示结果提示条', alertCount === 0, `alerts=${alertCount}`)

  // ---------------------------------------------------------------- 4. 无异常
  lastStep = 'done'
  check('全程无 JS / 接口异常', errors.length === 0, errors.slice(0, 3).join(' || '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + (e?.stack || e?.message || e))
} finally {
  await browser.close()
}

console.log(`\n断言 ${pass + fail}：OK ${pass}，FAIL ${fail}，异常 ${errors.length}`)
process.exit(fail === 0 ? 0 : 1)
