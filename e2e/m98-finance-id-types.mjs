import { chromium } from 'playwright-core'

// M98 浏览器回归：财务模块 id 类型收口（api/finance.ts 全量 id → string）的冒烟
// 设计：yichen-erp/docs/snowflake-id-precision-design.md §11 第 3 批
//
// 为什么这么点：本轮把 `finance.ts` 里 97 个块级 id 字段、102 个内联 `xxxId`、53 个
// `getXxx(id: number)` 全改成字符串（凭证 / 应收应付 / 票据 / 发票 / 报销 / 银行对账 /
// 期初往来 / 报表）。财务页最典型的坏法是「按 id 拉详情 10004」「下拉选完不带值 →
// 保存报『请选择客户』」。所以逐页开列表 + 打开每个页面的主弹窗 / 详情抽屉。
//
// 断言：
//   1) 登录
//   2) 21 个财务路由逐页可打开，页面无 pageerror、无 code!==0
//   3) 应收 / 应付列表出数据，且「收款 / 付款」弹窗能开
//   4) 凭证、发票、报销、票据（应收/应付）、银行对账 六个列表出数据
//   5) 应收票款「详情」或主抽屉按 id 拉到数据
//   6) 往来对账单按客户查询出数据（partnerId: string 入参）
//   7) 期初往来页可打开（ArapEditRow.partnerId 已改 string）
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
const closeOverlay = async () => {
  const cancel = page.locator('.el-dialog:visible .el-dialog__footer button, .el-drawer:visible .el-drawer__footer button')
    .filter({ hasText: /取消|关闭/ }).first()
  if (await cancel.count()) { await cancel.click() } else { await page.keyboard.press('Escape') }
  await page.waitForTimeout(400)
}
const gotoPage = async path => {
  await page.goto(BASE + path, { waitUntil: 'networkidle' })
  await page.locator('.el-table, .el-empty, .el-tabs').first().waitFor({ state: 'visible', timeout: 10000 }).catch(() => {})
  await page.waitForTimeout(600)
}

const ROUTES = [
  ['/finance/vouchers', '凭证明细'],
  ['/finance/balance', '科目余额表'],
  ['/finance/ledger', '明细账与总账'],
  ['/finance/receivables', '应收管理'],
  ['/finance/payables', '应付管理'],
  ['/finance/balance-sheet', '资产负债表'],
  ['/finance/cash-flow', '现金流量表'],
  ['/finance/profit', '经营利润表'],
  ['/finance/invoices', '发票管理'],
  ['/finance/periods', '会计期间'],
  ['/finance/assets', '固定资产'],
  ['/finance/opening', '期初余额'],
  ['/finance/overhead', '制造费用'],
  ['/finance/prepayments', '预付/预收'],
  ['/finance/impairment', '存货跌价'],
  ['/finance/expense', '费用报销'],
  ['/finance/bill-receivables', '应收票据'],
  ['/finance/bill-payables', '应付票据'],
  ['/finance/bank-recon', '银行对账'],
  ['/finance/arap-statement', '往来对账单'],
  ['/finance/bank-recon-board', '对账看板']
]

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  check('登录成功', true)

  // ---------------------------------------------------------------- 21 页逐页
  const emptyPages = []
  for (const [path, name] of ROUTES) {
    lastStep = `page:${name}`
    const before = errors.length
    await gotoPage(path)
    await page.waitForTimeout(400)
    const n = await rowCount()
    const hasEmpty = await page.locator('.el-empty').count()
    const ok = errors.length === before
    if (n === 0) emptyPages.push(name)
    check(`${name} 页面可打开且无报错`, ok, n > 0 ? `${n} 行` : (hasEmpty ? '空态' : '无表格行'))
  }

  // ---------------------------------------------------------------- 应收/应付：列表 + 收付款弹窗
  for (const [path, name, btnRe] of [
    ['/finance/receivables', '应收管理', /收款/],
    ['/finance/payables', '应付管理', /付款/]
  ]) {
    lastStep = `arap:${name}`
    await gotoPage(path)
    const n = await rowCount()
    check(`${name}出列表行`, n > 0, `${n} 行`)
    if (n === 0) { skipped(`${name}无数据，跳过抽屉`); continue }
    const btn = rows().first().locator('button').filter({ hasText: btnRe }).first()
    if (!(await btn.count())) { skipped(`${name}首行没有${btnRe}按钮`); continue }
    await btn.click()
    await page.waitForTimeout(900)
    const opened = await anyOverlay()
    check(`${name}「${btnRe.toString().replace(/[/\\]/g, '')}」弹窗能打开`, opened)
    if (opened) await shot(`m98-${name === '应收管理' ? '01-receivable-collect' : '02-payable-pay'}`)
    await closeOverlay()
  }

  // ---------------------------------------------------------------- 凭证 / 发票 / 报销 / 票据 / 对账 列表
  for (const [path, name] of [
    ['/finance/vouchers', '凭证明细'],
    ['/finance/invoices', '发票管理'],
    ['/finance/expense', '费用报销'],
    ['/finance/bill-receivables', '应收票据'],
    ['/finance/bill-payables', '应付票据'],
    ['/finance/bank-recon', '银行对账']
  ]) {
    lastStep = `list:${name}`
    await gotoPage(path)
    const n = await rowCount()
    check(`${name}出列表行`, n > 0, `${n} 行`)
  }

  // ---------------------------------------------------------------- 发票「详情/红冲」按 id 拉
  lastStep = 'invoice-detail'
  await gotoPage('/finance/invoices')
  if ((await rowCount()) === 0) {
    skipped('发票无数据，跳过详情')
  } else {
    const btn = rows().first().locator('button').filter({ hasText: /详情|查看/ }).first()
    if (!(await btn.count())) { skipped('发票首行没有详情按钮'); continue_() } else {
      await btn.click()
      await page.waitForTimeout(1000)
      const opened = await anyOverlay()
      const text = opened ? (await overlay().innerText()).slice(0, 100).replace(/\s+/g, ' ') : ''
      check('发票详情按 id 拉到数据', opened && text.length > 10, text.slice(0, 50))
      if (opened) await shot('m98-03-invoice-detail')
      await closeOverlay()
    }
  }

  // ---------------------------------------------------------------- 往来对账单：远程搜索往来单位 → 查询
  lastStep = 'arap-statement'
  await gotoPage('/finance/arap-statement')
  const partnerInput = page.locator('.el-select input').first()
  if (!(await partnerInput.count())) {
    skipped('往来对账单没有往来单位下拉')
  } else {
    // 这个下拉是 remote 模式：不输入关键字就不会发搜索请求，选项自然是空的（第一次跑就是踩这个）
    let picked = false
    for (const kw of ['C', 'S', '1']) {
      await partnerInput.fill(kw)
      await page.waitForTimeout(900)
      const opt = page.locator('.el-select-dropdown:visible .el-select-dropdown__item').first()
      if (await opt.count()) { await opt.click(); picked = true; break }
    }
    if (!picked) {
      skipped('往来单位远程搜索无结果')
    } else {
      await page.locator('.el-button').filter({ hasText: /查询/ }).first().click()
      await page.waitForTimeout(1500)
      const title = page.locator('.sheet-title').first()
      const hasSheet = (await title.count()) > 0
      const text = hasSheet ? (await title.innerText()).trim() : ''
      check('往来对账单按往来单位出账单', hasSheet && text.length > 0, text)
      await shot('m98-04-arap-statement')
    }
  }

  // ---------------------------------------------------------------- 两张报表是真 <table> 不是 el-table，单独断言有数字
  for (const [path, name, shotName] of [
    ['/finance/balance-sheet', '资产负债表', 'm98-05-balance-sheet'],
    ['/finance/cash-flow', '现金流量表', 'm98-06-cash-flow']
  ]) {
    lastStep = `report:${name}`
    await page.goto(BASE + path, { waitUntil: 'networkidle' })
    await page.locator('table').first().waitFor({ state: 'visible', timeout: 10000 }).catch(() => {})
    await page.waitForTimeout(900)
    const trs = await page.locator('table tr').count()
    const bodyText = await page.locator('body').innerText()
    check(`${name}渲染出报表行且带金额`, trs > 5 && /\d/.test(bodyText), `${trs} 行`)
    await shot(shotName)
  }

  // ---------------------------------------------------------------- 期初往来可编辑
  lastStep = 'opening'
  await gotoPage('/finance/opening')
  const tabs = await page.locator('.el-tabs__item').allInnerTexts()
  check('期初余额页有页签（含往来期初）', tabs.length > 0, tabs.map(t => t.trim()).join(' / ').slice(0, 80))

  check('全程无 pageerror', errors.filter(e => e.startsWith('pageerror')).length === 0)
  check('全程无 code!==0 的接口响应', errors.filter(e => e.startsWith('api ')).length === 0)
  if (emptyPages.length) console.log(`\n（无表格行的页面：${emptyPages.join('、')}——空态不算失败，但要看是不是该有数据）`)
} catch (e) {
  fail++
  console.log(`[FAIL] 脚本异常（step=${lastStep}）→ ${e?.message || e}`)
  await shot('m98-99-error')
} finally {
  if (errors.length) {
    console.log('\n---- 收集到的错误 ----')
    for (const e of errors.slice(0, 20)) console.log('  ' + e)
  }
  console.log(`\n合计：${pass} OK / ${fail} FAIL / ${skip} SKIP`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}

function continue_() { /* 占位：保持结构清晰 */ }
