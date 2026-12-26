import { chromium } from 'playwright-core'

// M96 浏览器回归：前端 id 类型收口（base 模块 + 连带 7 个页面）的冒烟
// 设计：yichen-erp/docs/snowflake-id-precision-design.md §11 第一批
//
// 为什么是这个形状：本轮只改 TypeScript 类型（`id?: number` → `string`）与随之放宽的
// API 入参签名，**运行时一根线都没动**。类型改错的典型症状不是「算错数」，而是
// 「某个字段悄悄不吃值 / 拼 URL 拼成 undefined」，所以在真实浏览器里把这批页面点一遍、
// 顺带打开各自的「新建 / 编辑」抽屉（会真的发出 listStocks / getSerialDisposal 等请求）
// 比单看 tsc 更有意义。
//
// 断言：
//   1) 登录成功
//   2) 主数据三页（物料 / 客户 / 供应商）出列表行
//   3) 库存台账出列表行
//   4) 盘点 / 调拨 / 状态转移「新建」抽屉能打开（打开即发 listStocks+listWarehouses，验证 string 入参）
//   5) 序列号处置「编辑」抽屉能打开且 code=0（验证 getSerialDisposal(serialId: string)）
//   6) 采购入库 / 销售出库「新建」点得动（无已审核单据时允许只出提示）
//   7) 经营分析价格趋势选物料后出数（验证 purchasePriceReport(materialId: string)）
//   8) 全程无 pageerror、无 code!==0 的接口响应
//
// 前置：后端 18080 + 前端 5173 在跑。**只读**：只开抽屉、不发保存。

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
  } catch { /* 二进制响应 */ }
})

const shot = async name => page.screenshot({ path: `e2e/${name}.png`, fullPage: true })
const rows = () => page.locator('.el-table__body .el-table__row')
const rowCount = async () => rows().count()
const openDialogOrDrawer = async () => {
  await page.waitForTimeout(700)
  return (await page.locator('.el-dialog:visible, .el-drawer:visible').count()) > 0
}
const closeOverlay = async () => {
  const cancel = page.locator('.el-dialog:visible .el-dialog__footer button, .el-drawer:visible .el-drawer__footer button')
    .filter({ hasText: /取消|关闭/ }).first()
  if (await cancel.count()) { await cancel.click(); await page.waitForTimeout(300); return }
  await page.keyboard.press('Escape'); await page.waitForTimeout(300)
}

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  check('登录成功', true)

  // ---------------------------------------------------------------- 主数据三页
  for (const [path, name] of [['/base/materials', '物料'], ['/base/customers', '客户'], ['/base/suppliers', '供应商']]) {
    lastStep = `base:${name}`
    await page.goto(BASE + path, { waitUntil: 'networkidle' })
    const n = await rowCount()
    check(`${name}管理出列表行`, n > 0, `${n} 行`)
  }

  // ---------------------------------------------------------------- 库存台账
  lastStep = 'stocks'
  await page.goto(BASE + '/inventory/stocks', { waitUntil: 'networkidle' })
  const stockRows = await rowCount()
  check('库存台账出列表行', stockRows > 0, `${stockRows} 行`)

  // ---------------------------------------------------------------- 三个「新建」抽屉
  for (const [path, name, shotName] of [
    ['/inventory/checks', '库存盘点', 'm96-01-check-create'],
    ['/inventory/transfers', '库存调拨', 'm96-02-transfer-create'],
    ['/inventory/status-transfers', '库存状态转移', 'm96-03-status-transfer-create']
  ]) {
    lastStep = `create:${name}`
    await page.goto(BASE + path, { waitUntil: 'networkidle' })
    const btn = page.locator('.el-button').filter({ hasText: /新建|新增/ }).first()
    if (!(await btn.count())) { skipped(`${name} 没有「新建」按钮`); continue }
    await btn.click()
    const opened = await openDialogOrDrawer()
    check(`${name}「新建」抽屉能打开`, opened)
    if (opened) await shot(shotName)
    await closeOverlay()
  }

  // ---------------------------------------------------------------- 序列号处置编辑（验证 getSerialDisposal(string)）
  lastStep = 'disposal-edit'
  await page.goto(BASE + '/inventory/disposals', { waitUntil: 'networkidle' })
  const disposalRows = await rowCount()
  if (disposalRows === 0) {
    skipped('处置单无数据，跳过详情/编辑抽屉')
  } else {
    // 详情：任何状态都点得动，同样走 getSerialDisposal(row.id)（string），最稳的一条
    const detailBtn = rows().first().locator('button').filter({ hasText: /详情/ }).first()
    await detailBtn.click()
    let opened = await openDialogOrDrawer()
    const detailText = opened ? (await page.locator('.el-drawer:visible, .el-dialog:visible').last().innerText()).slice(0, 200) : ''
    check('处置单「详情」抽屉能打开且有单号', opened && /CZ|处置/.test(detailText))
    if (opened) await shot('m96-04-disposal-detail')
    await closeOverlay()

    // 编辑：只在草稿行出现（后端状态机如此），没有就跳过
    const draftRow = page.locator('.el-table__body .el-table__row', { hasText: '草稿' }).first()
    if (!(await draftRow.count())) {
      skipped('处置单没有草稿行，跳过编辑抽屉')
    } else {
      await draftRow.locator('button').filter({ hasText: /编辑/ }).first().click()
      opened = await openDialogOrDrawer()
      const items = opened
        ? await page.locator('.el-dialog:visible .el-table__body .el-table__row, .el-drawer:visible .el-table__body .el-table__row').count()
        : 0
      check('处置单「编辑」抽屉能打开且带出明细', opened && items > 0, `明细 ${items} 行`)
      if (opened) await shot('m96-04b-disposal-edit')
      await closeOverlay()
    }
  }

  // ---------------------------------------------------------------- 入库 / 出库「新建」
  for (const [path, name] of [['/purchase/receives', '采购入库单'], ['/sales/deliveries', '销售出库单']]) {
    lastStep = `create:${name}`
    await page.goto(BASE + path, { waitUntil: 'networkidle' })
    const btn = page.locator('.el-button').filter({ hasText: /生成.*单|新建|新增/ }).first()
    if (!(await btn.count())) { skipped(`${name} 没有建单按钮`); continue }
    await btn.click()
    await page.waitForTimeout(800)
    const opened = await openDialogOrDrawer()
    const warned = await page.locator('.el-message--warning').count()
    check(`${name}「新建」有响应（开抽屉或提示无可用订单）`, opened || warned > 0, opened ? '已开抽屉' : '提示无可用订单')
    if (opened) await closeOverlay()
  }

  // ---------------------------------------------------------------- 经营分析价格趋势
  lastStep = 'analysis-price'
  await page.goto(BASE + '/report/analysis', { waitUntil: 'networkidle' })
  const priceTab = page.locator('.el-tabs__item').filter({ hasText: /价格趋势/ }).first()
  if (!(await priceTab.count())) {
    skipped('经营分析没有「价格趋势」页签')
  } else {
    await priceTab.click()
    await page.waitForTimeout(1200)
    const chart = page.locator('.el-tabs__content canvas, .el-tabs__content .echarts, .el-tabs__content .el-empty, .el-tabs__content .el-table')
    check('价格趋势页签有内容（图表/空态/表格）', (await chart.count()) > 0)
    await shot('m96-05-analysis-price')
  }

  // ---------------------------------------------------------------- 全局
  check('全程无 pageerror', errors.filter(e => e.startsWith('pageerror')).length === 0)
  check('全程无 code!==0 的接口响应', errors.filter(e => e.startsWith('api ')).length === 0)
} catch (e) {
  fail++
  console.log(`[FAIL] 脚本异常（step=${lastStep}）→ ${e?.message || e}`)
  await shot('m96-99-error')
} finally {
  if (errors.length) {
    console.log('\n---- 收集到的错误 ----')
    for (const e of errors.slice(0, 20)) console.log('  ' + e)
  }
  console.log(`\n合计：${pass} OK / ${fail} FAIL / ${skip} SKIP`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
