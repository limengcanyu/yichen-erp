import { chromium } from 'playwright-core'

// M95 浏览器回归：雪花 id 精度（两处真实缺陷的双向锁）
// 设计：yichen-erp/docs/snowflake-id-precision-design.md §7
//
// 断言：
//   1) 系统角色页：内置「超级管理员」的删除按钮必须禁用（缺陷 B：`row.id === 1` 恒 false）
//   2) 同页非内置角色的删除按钮必须可用（证明不是「整表禁用」蒙对）
//   3) 库存成本重估页：打开某行「详情」，`/cost-adjusts/{id}` 必须 code=0（缺陷 A：`Number(row.id)` → 10004）
//   4) 抽屉里的「调整单号」必须与列表该行单号一致
//   5) 全程无 pageerror、无其它 code!==0
//
// 前置：后端 18080 + 前端 5173 在跑；库里至少一条 `inv_cost_adjust`（只读，不造数不改数据）。
// 跑法：在仓库根执行 `node e2e/m95-id-precision.mjs`。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1200 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

/** 本用例自己断言的接口不参与「异常响应」收集（缺陷 A 修前就是 10004，由第 3 条断言负责） */
let expectDetailFailure = true
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  const isDetail = /\/inventory\/cost-adjusts\/\d+/.test(u)
  if (isDetail && expectDetailFailure) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 二进制响应 */ }
})

const shot = async name => page.screenshot({ path: `e2e/${name}.png`, fullPage: true })
const rowOf = text => page.locator('.el-table__body .el-table__row', { hasText: text }).first()
const visibleDrawer = () => page.locator('.el-drawer:visible').last()

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ------------------------------------------------------------ 1. 系统角色页（缺陷 B）
  lastStep = 'roles'
  await page.goto(BASE + '/system/roles', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)

  const builtinRow = rowOf('超级管理员')
  check('角色页找到「超级管理员」行', await builtinRow.count() > 0)
  const builtinDelete = builtinRow.getByRole('button', { name: '删除' }).first()
  const builtinDisabled = await builtinDelete.isDisabled().catch(() => null)
  check('内置角色「超级管理员」的删除按钮禁用', builtinDisabled === true, `disabled=${builtinDisabled}`)
  await shot('m95-01-roles')

  // 非内置角色必须在（否则上面那条可能是「全表禁用」蒙对）
  const otherRows = page.locator('.el-table__body .el-table__row')
  const rowCount = await otherRows.count()
  let otherEnabled = null
  for (let i = 0; i < rowCount; i++) {
    const r = otherRows.nth(i)
    if ((await r.innerText()).includes('超级管理员')) continue
    otherEnabled = !(await r.getByRole('button', { name: '删除' }).first().isDisabled())
    break
  }
  check('非内置角色的删除按钮可用（不是整表禁用）', otherEnabled === true, `enabled=${otherEnabled}`)

  // ------------------------------------------------------------ 2. 成本重估详情（缺陷 A）
  lastStep = 'cost-adjusts'
  await page.goto(BASE + '/inventory/cost-adjusts', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)

  const firstRow = page.locator('.el-table__body .el-table__row').first()
  check('成本重估页有数据行', await firstRow.count() > 0)
  // 第 1 列就是「调整单号」
  const listDocNo = (await firstRow.locator('td').nth(0).innerText().catch(() => '')).trim()

  const [detailResp] = await Promise.all([
    page.waitForResponse(r => /\/inventory\/cost-adjusts\/\d+$/.test(r.url()), { timeout: 20000 }).catch(() => null),
    firstRow.getByRole('button', { name: '详情' }).first().click()
  ])
  await page.waitForTimeout(800)
  const detailBody = detailResp ? await detailResp.json().catch(() => null) : null
  check('详情接口返回 code=0（不是 10004 成本调整单不存在）',
    detailBody?.code === 0, detailBody ? `code=${detailBody.code} ${detailBody.message || ''}` : '没有发出请求')
  check('详情返回的 id 与请求的 id 一致（精度未丢）',
    !!detailBody?.data?.id && (!detailResp || String(detailBody.data.id) === detailResp.url().split('/').pop()),
    detailBody?.data?.id ? `data.id=${detailBody.data.id}` : '无 data')
  expectDetailFailure = false

  const drawerDocNo = (await visibleDrawer().locator('.el-descriptions__content').first().innerText().catch(() => '')).trim()
  check('抽屉「调整单号」与列表该行一致', !!drawerDocNo && drawerDocNo === listDocNo, `${drawerDocNo} vs ${listDocNo}`)
  await shot('m95-02-cost-adjust-detail')

  check('全程无 pageerror / 异常响应', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + (e?.stack || e?.message || e))
  await shot('m95-99-error').catch(() => {})
} finally {
  await browser.close()
  console.log(`\n结果：${pass} OK / ${fail} FAIL`)
  if (fail > 0) process.exitCode = 1
}
