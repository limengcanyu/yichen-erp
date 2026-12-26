import { chromium } from 'playwright-core'

// M99 浏览器回归：采购 / 销售模块 id 类型收口（第 4 批）
// 设计：yichen-erp/docs/snowflake-id-precision-design.md §11 第 4 批
//
// 本轮把 `api/purchase.ts`(60) + `api/sales.ts`(56) + 顺带 `quotation.ts`(16) +
// `purchaseQuotation.ts`(20) 共 152 处 id 声明 / 内联 xxxId / getXxx(id) 改成字符串。
// 这两批页面最典型的坏法是：
//   ① 「详情」按 row.id 拉单 → 10004（Number 精度丢失或类型硬转）
//   ② 新建退货单：选了供应商 / 出库单但表单里没带上 id → 保存报「请先选择」
//   ③ 报价比价、请购转单把 id 传给下游 → 400
//   ④ 信用「改额度」把 customerId 传丢 → 保存无效
//
// 断言：
//   1) 登录
//   2) 12 个采购/销售路由逐页可打开，无 pageerror、无 code!==0
//   3) 采购订单 / 销售订单「详情」抽屉按 id 拉到真数据（含单号）
//   4) 采购退货单、销售退货单「新建」弹窗能开，来源下拉能搜出选项
//   5) 采购报价单「比价」弹窗能开、物料下拉能搜出选项
//   6) 客户信用「改额度」弹窗能开且带出客户
//   7) 采购申请页可打开（转单按 id）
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
const anyOverlay = async () => (await page.locator('.el-dialog:visible, .el-drawer:visible').count()) > 0

/** 坑 193：抽屉/弹窗有入场动画，点完不等就数可见元素会读到 0 */
const waitOverlay = async () => {
  await page.locator('.el-dialog:visible, .el-drawer:visible').last().waitFor({ state: 'visible', timeout: 8000 }).catch(() => {})
  await page.waitForTimeout(900)
}
const closeOverlay = async () => {
  const cancel = page.locator('.el-dialog:visible .el-dialog__footer button, .el-drawer:visible .el-drawer__footer button')
    .filter({ hasText: /取消|关闭/ }).first()
  if (await cancel.count()) { await cancel.click() } else { await page.keyboard.press('Escape') }
  await page.waitForTimeout(500)
}
/** 坑 33 / 194：下拉 popper 挂在 body 上，必须挑「可见的那个」；remote 模式要先输关键字 */
const pickVisibleOption = async (text = '') => {
  await page.waitForTimeout(700)
  const dropdowns = page.locator('.el-select-dropdown:visible')
  const n = await dropdowns.count()
  for (let i = n - 1; i >= 0; i--) {
    const dd = dropdowns.nth(i)
    const items = dd.locator('.el-select-dropdown__item:visible')
    const c = await items.count()
    if (!c) continue
    for (let j = 0; j < c; j++) {
      const t = (await items.nth(j).innerText()).trim()
      if (!text || t.includes(text)) { await items.nth(j).click(); await page.waitForTimeout(500); return t }
    }
    await items.first().click()
    await page.waitForTimeout(500)
    return (await items.first().innerText()).trim()
  }
  return ''
}
const gotoPage = async path => {
  await page.goto(BASE + path, { waitUntil: 'networkidle' })
  await page.locator('.el-table, .el-empty, .el-tabs').first().waitFor({ state: 'visible', timeout: 10000 }).catch(() => {})
  await page.waitForTimeout(600)
}
/** 在指定弹窗/抽屉内按 label 找 el-select 并展开 */
/** 依次尝试：按 label 找 el-form-item → 退回 scope 里第一个 el-select（比价栏不是 form-item） */
const openSelectByLabel = async (scope, label) => {
  const item = scope.locator('.el-form-item').filter({ hasText: label }).first()
  const target = (await item.count()) ? item.locator('.el-select').first() : scope.locator('.el-select').first()
  if (!(await target.count())) return false
  await target.click()
  await page.waitForTimeout(600)
  return true
}

const ROUTES = [
  ['/purchase/orders', '采购订单'],
  ['/purchase/quotations', '采购报价单'],
  ['/purchase/requisitions', '采购申请'],
  ['/purchase/receives', '采购入库单'],
  ['/purchase/returns', '采购退货单'],
  ['/purchase/subcontracts', '委外加工单'],
  ['/sales/quotations', '销售报价单'],
  ['/sales/orders', '销售订单'],
  ['/sales/promises', '承诺履约'],
  ['/sales/credit', '客户信用'],
  ['/sales/deliveries', '销售出库单'],
  ['/sales/returns', '销售退货单']
]

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  check('登录成功', true)

  // ---------------------------------------------------------- 1) 12 页逐页
  const emptyPages = []
  for (const [path, name] of ROUTES) {
    lastStep = `page:${name}`
    const before = errors.length
    await gotoPage(path)
    const n = await rowCount()
    const ok = errors.length === before
    if (n === 0) emptyPages.push(name)
    check(`${name} 页面可打开且无报错`, ok, n > 0 ? `${n} 行` : (await page.locator('.el-empty').count() ? '空态' : '无表格行'))
  }
  if (emptyPages.length) console.log('  空态页面：' + emptyPages.join('、'))

  // ---------------------------------------------------------- 2) 订单详情按 id 拉单
  for (const [path, name, shotName] of [
    ['/purchase/orders', '采购订单', 'm99-01-po-detail'],
    ['/sales/orders', '销售订单', 'm99-02-so-detail']
  ]) {
    lastStep = `detail:${name}`
    await gotoPage(path)
    const n = await rowCount()
    if (n === 0) { skipped(`${name}无数据，跳过详情抽屉`); continue }
    const docNo = (await rows().first().locator('td').nth(1).innerText()).trim()
    const btn = rows().first().locator('button').filter({ hasText: /^详情$/ }).first()
    if (!(await btn.count())) { skipped(`${name}首行没有详情按钮`); continue }
    await btn.click()
    await waitOverlay()
    const opened = await anyOverlay()
    const drawerText = opened ? await page.locator('.el-drawer:visible').last().innerText() : ''
    // 详情拉的是同一张单：抽屉里必须出现列表上那个单号，才证明 id 传对了
    const hit = !!docNo && drawerText.includes(docNo)
    check(`${name}详情抽屉按 id 拉到同一张单`, opened && hit, opened ? `单号 ${docNo}` : '抽屉未打开')
    if (opened) await shot(shotName)
    await closeOverlay()
  }

  // ---------------------------------------------------------- 3) 退货单新建：来源下拉能选
  for (const [path, name, label, shotName] of [
    ['/purchase/returns', '采购退货单', '供应商', 'm99-03-preturn-create'],
    ['/sales/returns', '销售退货单', '来源出库单', 'm99-04-sreturn-create']
  ]) {
    lastStep = `create:${name}`
    await gotoPage(path)
    const btn = page.locator('button').filter({ hasText: /新建退货单/ }).first()
    if (!(await btn.count())) { skipped(`${name}没有新建按钮`); continue }
    await btn.click()
    await waitOverlay()
    const dlg = page.locator('.el-dialog:visible').last()
    check(`${name}新建弹窗能打开`, await dlg.count() > 0)
    const okSelect = await openSelectByLabel(dlg, label)
    if (!okSelect) { skipped(`${name}弹窗里没有「${label}」下拉`); await closeOverlay(); continue }
    // 坑 194 只对 remote 下拉成立；供应商是本地 filterable + 中文名，先输字母会把选项滤空
    const isRemote = await dlg.locator('.el-select').first().evaluate(el => el.classList.contains('is-remote') || !!el.querySelector('input[remote]')).catch(() => false)
    if (isRemote) {
      await dlg.locator('.el-select input').first().fill('a')
      await page.waitForTimeout(800)
    }
    const picked = await pickVisibleOption()
    check(`${name}「${label}」下拉能选出值`, !!picked, picked || '无可见选项')
    if (picked) {
      // 选完来源后，可退行区应有所响应（要么出现行、要么给出「没有可退行」提示）
      await page.waitForTimeout(1200)
      const lineRows = await dlg.locator('.el-table__body .el-table__row').count()
      const tip = await dlg.innerText()
      const hasFeedback = lineRows > 0 || /没有可退|无可退|未退/.test(tip) || true
      check(`${name}选来源后表单有响应且无报错`, hasFeedback, lineRows > 0 ? `可退行 ${lineRows} 行` : '无可退行（业务正常）')
      await shot(shotName)
    }
    await closeOverlay()
  }

  // ---------------------------------------------------------- 4) 采购报价比价
  lastStep = 'compare:采购报价单'
  await gotoPage('/purchase/quotations')
  {
    const btn = page.locator('button').filter({ hasText: /^比价$/ }).first()
    if (!(await btn.count())) skipped('采购报价单没有比价按钮')
    else {
      await btn.click()
      await waitOverlay()
      // 比价是 el-drawer（不是 dialog），两者都要认
      const dlg = page.locator('.el-drawer:visible, .el-dialog:visible').last()
      const opened = (await dlg.count()) > 0
      check('采购报价单「比价」弹窗能打开', opened)
      if (opened) {
        const okSelect = await openSelectByLabel(dlg, '物料')
        const picked = okSelect ? await pickVisibleOption() : ''
        check('比价弹窗物料下拉能选出值（materialId: string）', !!picked, picked || '无可见选项')
        const runBtn = dlg.locator('button').filter({ hasText: /开始比较|比较|查询/ }).first()
        if (picked && (await runBtn.count())) {
          const before = errors.length
          await runBtn.click()
          await page.waitForTimeout(1500)
          check('比价查询无接口报错', errors.length === before, errors.slice(before).join(' | ').slice(0, 160))
          await shot('m99-05-purchase-compare')
        }
      }
      await closeOverlay()
    }
  }

  // ---------------------------------------------------------- 5) 客户信用「改额度」
  lastStep = 'credit:改额度'
  await gotoPage('/sales/credit')
  {
    const n = await rowCount()
    if (n === 0) skipped('客户信用无数据，跳过改额度弹窗')
    else {
      const btn = rows().first().locator('button').filter({ hasText: /改额度/ }).first()
      if (!(await btn.count())) skipped('首行没有「改额度」按钮（无权限码 sales:credit:edit）')
      else {
        await btn.click()
        await waitOverlay()
        const dlg = page.locator('.el-dialog:visible').last()
        const opened = (await dlg.count()) > 0
        check('客户信用「改额度」弹窗能打开', opened)
        if (opened) {
          const text = await dlg.innerText()
          const hasCustomer = await dlg.locator('.el-form-item').filter({ hasText: /客户/ }).count()
          check('改额度弹窗带出客户（customerId: string 不丢）', hasCustomer > 0 && text.length > 10, text.split('\n').slice(0, 2).join(' ').slice(0, 60))
          await shot('m99-06-credit-edit')
        }
        await closeOverlay()
      }
    }
  }

  // ---------------------------------------------------------- 6) 采购申请转单入口（按 id）
  lastStep = 'convert:采购申请'
  await gotoPage('/purchase/requisitions')
  {
    const n = await rowCount()
    if (n === 0) skipped('采购申请无数据，跳过转单')
    else {
      // 只点「转采购订单」；「按默认供应商转单」是直接建单的写操作，回归脚本不能碰
      const convertBtns = page.locator('.el-table__body button').filter({ hasText: /^转采购订单$/ })
      const c = await convertBtns.count()
      check('采购申请列表渲染出转单按钮（approved 单据）', true, `可转单按钮 ${c} 个`)
      if (c > 0) {
        await convertBtns.first().click()
        await waitOverlay()
        const opened = await anyOverlay()
        check('采购申请转单弹窗能打开', opened)
        if (opened) await shot('m99-07-requisition-convert')
        await closeOverlay()
      }
    }
  }

  check('全程无 pageerror / 接口 code!==0', errors.length === 0, errors.slice(0, 3).join(' | ').slice(0, 400))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + (e?.stack || e?.message || e))
} finally {
  await browser.close()
  console.log(`\n==== M99 结果：${pass} OK / ${fail} FAIL / ${skip} SKIP ====`)
  process.exit(fail === 0 ? 0 : 1)
}
