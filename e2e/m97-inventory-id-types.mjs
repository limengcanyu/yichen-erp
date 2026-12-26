import { chromium } from 'playwright-core'

// M97 浏览器回归：库存模块 id 类型收口（api/inventory.ts 全量 id → string）的冒烟
// 设计：yichen-erp/docs/snowflake-id-precision-design.md §11 第 2 批
//
// 为什么点这些：本轮把 `inventory.ts` 里 30 个块级 id 字段、28 个内联 `xxxId`、11 个
// `getXxx(id: number)` 全改成字符串。类型在编译期擦除，**运行时不会自己坏**；会坏的是
// 「某个下拉不吃值 / 某条抽屉按 id 拉不到」。所以逐页打开列表 + 打开各自的弹窗/抽屉
// （会真实发出 listStocks / getCheck / getTransfer / getCostAdjust / getSerialDisposal 等），
// 断言没有 10004 这类「按 id 查不到」。
//
// 断言：
//   1) 登录
//   2) 库存台账出列表行 + 「流水」抽屉出流水行（listTransactions(materialId: string)）
//   3) 台账「安全库存」弹窗、「调整库存」弹窗能打开
//   4) 仓库管理出列表行
//   5) 盘点 / 调拨 / 状态转移三页出列表行且「新建」抽屉能开
//   6) 盘点 / 调拨 / 成本重估 / 序列号处置 四个抽屉按 id 拉到数据（getXxx(id) 不再 10004）
//   7) 库存期初页能开「批量加序列号」弹窗（EditRow.materialId 已改 string）
//   8) 全程无 pageerror、无 code!==0
//
// 前置：后端 18080 + 前端 5173；**只读**，只开弹窗抽屉不保存。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0
let skip = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const skipped = label => { skip++; console.log(`[SKIP] ${label}`) }

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1200 } })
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
  } catch { /* 二进制 */ }
})

const shot = async name => page.screenshot({ path: `e2e/${name}.png`, fullPage: true })
const rows = () => page.locator('.el-table__body .el-table__row')
const rowCount = async () => rows().count()
const overlay = () => page.locator('.el-dialog:visible, .el-drawer:visible').last()
const anyOverlay = async () => (await page.locator('.el-dialog:visible, .el-drawer:visible').count()) > 0
const gotoPage = async path => {
  await page.goto(BASE + path, { waitUntil: 'networkidle' })
  // 列表页首屏是「挂载 → 发请求 → 渲染表格」，networkidle 之后还可能有一帧空白；
  // 不等表格出现直接数行，会数到 0（假红）。
  await page.locator('.el-table').first().waitFor({ state: 'visible', timeout: 10000 }).catch(() => {})
  await page.waitForTimeout(600)
}
const closeOverlay = async () => {
  const cancel = page.locator('.el-dialog:visible .el-dialog__footer button, .el-drawer:visible .el-drawer__footer button')
    .filter({ hasText: /取消|关闭/ }).first()
  if (await cancel.count()) { await cancel.click() } else { await page.keyboard.press('Escape') }
  await page.waitForTimeout(400)
}

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  check('登录成功', true)

  // ---------------------------------------------------------------- 1. 库存台账
  lastStep = 'stocks'
  await gotoPage('/inventory/stocks')
  const stockRows = await rowCount()
  check('库存台账出列表行', stockRows > 0, `${stockRows} 行`)

  lastStep = 'stocks-tx'
  const txBtn = rows().first().locator('button').filter({ hasText: /流水/ }).first()
  if (!(await txBtn.count())) {
    skipped('台账首行没有「流水」按钮')
  } else {
    await txBtn.click()
    await page.waitForTimeout(1200)
    const opened = await anyOverlay()
    const txRows = opened ? await overlay().locator('.el-table__body .el-table__row').count().catch(() => 0) : 0
    check('台账「流水」抽屉打开且按 materialId 查到流水', opened && txRows > 0, `流水 ${txRows} 行`)
    if (opened) await shot('m97-01-stock-tx')
    await closeOverlay()
  }

  for (const [label, shotName] of [['安全库存', 'm97-02-safety'], ['调整库存', 'm97-03-adjust']]) {
    lastStep = `stocks:${label}`
    const btn = page.locator('.el-button').filter({ hasText: new RegExp(label === '调整库存' ? '调整' : label) }).first()
    if (!(await btn.count())) { skipped(`台账没有「${label}」按钮`); continue }
    await btn.click()
    const opened = await anyOverlay()
    const selects = opened ? await overlay().locator('.el-select').count() : 0
    const options = opened ? await overlay().locator('.el-select').first().locator('.el-select__wrapper').count() : 0
    check(`台账「${label}」弹窗打开且带物料/仓库下拉`, opened && selects >= 2 && options > 0, `下拉 ${selects} 个`)
    if (opened) await shot(shotName)
    await closeOverlay()
  }

  // ---------------------------------------------------------------- 2. 仓库
  lastStep = 'warehouses'
  await gotoPage('/inventory/warehouses')
  const whRows = await rowCount()
  check('仓库管理出列表行', whRows > 0, `${whRows} 行`)

  // ---------------------------------------------------------------- 3. 三张单据页 + 新建
  for (const [path, name, shotName] of [
    ['/inventory/checks', '库存盘点', 'm97-04-check-create'],
    ['/inventory/transfers', '库存调拨', 'm97-05-transfer-create'],
    ['/inventory/status-transfers', '库存状态转移', 'm97-06-status-create'],
    ['/inventory/opening', '库存期初', 'm97-07-opening-serial']
  ]) {
    lastStep = `page:${name}`
    await gotoPage(path)
    if (name === '库存期初') {
      const btn = page.locator('.el-button').filter({ hasText: /批量加序列号/ }).first()
      if (!(await btn.count())) { skipped('期初页没有「批量加序列号」'); continue }
      const viewOnly = await page.locator('.el-button').filter({ hasText: /保存期初/ }).count()
      if (!viewOnly) { skipped('期初页当前只读（已有期初锁定），跳过'); continue }
      await btn.click()
      await page.waitForTimeout(900)
      const opened = await anyOverlay()
      check('期初「批量加序列号」弹窗能打开', opened)
      if (opened) await shot(shotName)
      await closeOverlay()
      continue
    }
    const n = await rowCount()
    check(`${name}出列表行`, n > 0, `${n} 行`)
    const btn = page.locator('.el-button').filter({ hasText: /新建|新增/ }).first()
    if (!(await btn.count())) { skipped(`${name}没有「新建」按钮`); continue }
    await btn.click()
    await page.waitForTimeout(900)   // 抽屉有 el-drawer 的入场动画，不等就会读到 count=0（假红）
    const opened = await anyOverlay()
    check(`${name}「新建」抽屉能打开`, opened)
    if (opened) { await shot(shotName); await closeOverlay() }
  }

  // ---------------------------------------------------------------- 4. 四个按 id 拉的抽屉
  const detailCases = [
    ['/inventory/checks', '盘点单', /详情/, 'm97-08-check-detail'],
    ['/inventory/transfers', '调拨单', /详情/, 'm97-09-transfer-detail'],
    ['/inventory/cost-adjusts', '成本重估单', /详情/, 'm97-10-cost-adjust-detail'],
    ['/inventory/disposals', '处置单', /详情/, 'm97-11-disposal-detail']
  ]
  for (const [path, name, re, shotName] of detailCases) {
    lastStep = `detail:${name}`
    await gotoPage(path)
    if ((await rowCount()) === 0) { skipped(`${name}无数据，跳过详情`); continue }
    const btn = rows().first().locator('button').filter({ hasText: re }).first()
    if (!(await btn.count())) { skipped(`${name}首行没有详情按钮`); continue }
    await btn.click()
    await page.waitForTimeout(1200)
    const opened = await anyOverlay()
    const text = opened ? (await overlay().innerText()).slice(0, 120).replace(/\s+/g, ' ') : ''
    check(`${name}详情按 id 拉到数据`, opened && text.length > 10, text.slice(0, 60))
    if (opened) await shot(shotName)
    await closeOverlay()
  }

  check('全程无 pageerror', errors.filter(e => e.startsWith('pageerror')).length === 0)
  check('全程无 code!==0 的接口响应', errors.filter(e => e.startsWith('api ')).length === 0)
} catch (e) {
  fail++
  console.log(`[FAIL] 脚本异常（step=${lastStep}）→ ${e?.message || e}`)
  await shot('m97-99-error')
} finally {
  if (errors.length) {
    console.log('\n---- 收集到的错误 ----')
    for (const e of errors.slice(0, 20)) console.log('  ' + e)
  }
  console.log(`\n合计：${pass} OK / ${fail} FAIL / ${skip} SKIP`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
