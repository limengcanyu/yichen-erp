import { chromium } from 'playwright-core'

// M100 浏览器回归：id 类型收口第 5 批（报表 / 委外 / 序列号 / 系统 / 开放平台 / 审批）
// 设计：yichen-erp/docs/snowflake-id-precision-design.md §11 第 5 批
//
// 本轮把最后 11 个 api 文件共 214 处 id 声明 / 内联 xxxId / getXxx(id) 改成字符串：
//   report.ts(52) purchaseSubcontract.ts(33) serial.ts(34) reportSubcontract.ts(25)
//   prepayment.ts(18) workflow.ts(12) batch.ts(14) role.ts(8) openapi.ts(5) org.ts(5) auth.ts(8)
//
// 这批页面最典型的坏法：
//   ① 报表按 materialId / warehouseId / supplierId 过滤 → 参数丢成 undefined 静默返回全量
//   ② 委外单「详情 / 提交 / 审批 / 驳回 / 删除」按 row.id 拉单 → 10004
//   ③ 序列号按物料 / 客户反查 → 传错 id 查出别的料
//   ④ 角色保存权限（permissionIds: string[]）、用户分配角色（roleIds: string[]）
//   ⑤ 审批痕迹 ApprovalTrace 按 bizId 拉流转记录
//
// 断言：
//   1) 登录
//   2) 13 个路由逐页可打开，无 pageerror、无 code!==0
//   3) 存货成本页逐 tab 切换（估值 / 成本明细账 / 对账）都能出数
//   4) 委外台账、序列号追溯、库龄分析 三张报表带筛选条件查询无报错
//   5) 委外加工单「详情」抽屉按 id 拉到同一张单
//   6) 序列号档案按物料筛选后列表有响应
//   7) 角色「分配权限」弹窗能开（permissionIds: string[]）
//   8) 用户列表「分配角色」弹窗能开（roleIds: string[]）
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
/** 坑 194 / 195：只有 remote 下拉才填关键字；本地 filterable 直接挑可见项 */
const pickVisibleOption = async () => {
  await page.waitForTimeout(700)
  const dropdowns = page.locator('.el-select-dropdown:visible')
  const n = await dropdowns.count()
  for (let i = n - 1; i >= 0; i--) {
    const items = dropdowns.nth(i).locator('.el-select-dropdown__item:visible')
    const c = await items.count()
    if (!c) continue
    const t = (await items.first().innerText()).trim()
    await items.first().click()
    await page.waitForTimeout(600)
    return t
  }
  return ''
}
const openSelectByLabel = async (scope, label) => {
  const item = scope.locator('.el-form-item, .filter-item, .el-col').filter({ hasText: label }).first()
  const target = (await item.count()) ? item.locator('.el-select').first() : scope.locator('.el-select').first()
  if (!(await target.count())) return false
  await target.click()
  await page.waitForTimeout(600)
  return true
}
const gotoPage = async path => {
  await page.goto(BASE + path, { waitUntil: 'networkidle' })
  await page.locator('.el-table, .el-empty, .el-tabs').first().waitFor({ state: 'visible', timeout: 10000 }).catch(() => {})
  await page.waitForTimeout(600)
}

const ROUTES = [
  ['/report/analysis', '经营分析'],
  ['/report/inventory-cost', '存货成本'],
  ['/report/work-order-cost', '工单成本'],
  ['/report/subcontract', '委外台账'],
  ['/report/serial-trace', '序列号追溯'],
  ['/report/stock-aging', '库龄分析'],
  ['/report/production-cost', '生产成本月结'],
  ['/purchase/subcontracts', '委外加工单'],
  ['/base/serials', '序列号档案'],
  ['/base/batches', '批次档案'],
  ['/system/roles', '角色管理'],
  ['/system/users', '用户管理'],
  ['/system/open-apps', '开放平台']
]

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  check('登录成功', true)

  // ---------------------------------------------------------- 1) 13 页逐页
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
  if (emptyPages.length) console.log('  空态/无表格行页面：' + emptyPages.join('、'))

  // ---------------------------------------------------------- 2) 存货成本逐 tab
  lastStep = 'tabs:存货成本'
  await gotoPage('/report/inventory-cost')
  {
    const tabs = page.locator('.el-tabs__item')
    const tn = await tabs.count()
    check('存货成本页有多个 tab', tn >= 2, `${tn} 个`)
    for (let i = 0; i < tn; i++) {
      lastStep = `tab:${i}`
      const before = errors.length
      await tabs.nth(i).click()
      await page.waitForTimeout(1200)
      const title = (await tabs.nth(i).innerText()).trim()
      const n = await rowCount()
      check(`存货成本「${title}」tab 无报错`, errors.length === before, n > 0 ? `${n} 行` : '无表格行')
      if (i === 0) await shot('m100-01-inventory-cost')
    }
  }

  // ---------------------------------------------------------- 3) 三张报表带筛选查询
  for (const [path, name, placeholder, shotName] of [
    ['/report/subcontract', '委外台账', '全部供应商', 'm100-02-subcontract-ledger'],
    ['/report/serial-trace', '序列号追溯', null, 'm100-03-serial-trace'],
    ['/report/stock-aging', '库龄分析', '全部仓库', 'm100-04-stock-aging']
  ]) {
    lastStep = `filter:${name}`
    await gotoPage(path)
    const before = errors.length
    // 报表筛选行不是 el-form-item，按 label 找会命中去表头；改按 placeholder 精确定位
    let okSelect = false
    if (placeholder) {
      const sel = page.locator('.el-select').filter({ hasText: placeholder }).first()
      if (await sel.count()) { await sel.click(); await page.waitForTimeout(600); okSelect = true }
    }
    if (!okSelect) okSelect = await openSelectByLabel(page.locator('body'), name === '序列号追溯' ? '物料' : '')
    if (!okSelect) { skipped(`${name}找不到筛选下拉`); continue }
    const picked = await pickVisibleOption()
    if (!picked) { skipped(`${name}「${label}」下拉无可选项`); continue }
    await page.waitForTimeout(1500)
    const n = await rowCount()
    const queryBtn = page.locator('button').filter({ hasText: /^(查询|搜索)$/ }).first()
    if (await queryBtn.count()) { await queryBtn.click(); await page.waitForTimeout(1500) }
    check(`${name}按筛选条件查询无报错`, errors.length === before, `${picked || '未选'} → ${n} 行`)
    await shot(shotName)
  }

  // ---------------------------------------------------------- 4) 委外加工单详情按 id
  lastStep = 'detail:委外加工单'
  await gotoPage('/purchase/subcontracts')
  {
    const n = await rowCount()
    if (n === 0) skipped('委外加工单无数据')
    else {
      const rowText = await rows().first().innerText()
      const docNo = (rowText.match(/\b[A-Z]{2,4}\d{6,8}-\d{3}\b/) || [''])[0]
      const btn = rows().first().locator('button').filter({ hasText: /^详情$/ }).first()
      if (!(await btn.count())) skipped('委外加工单首行没有详情按钮')
      else {
        await btn.click()
        await waitOverlay()
        const opened = await anyOverlay()
        const text = opened ? await page.locator('.el-drawer:visible, .el-dialog:visible').last().innerText() : ''
        check('委外加工单详情按 id 拉到同一张单', opened && !!docNo && text.includes(docNo), opened ? `单号 ${docNo}` : '抽屉未打开')
        if (opened) await shot('m100-05-subcontract-detail')
        await closeOverlay()
      }
    }
  }

  // ---------------------------------------------------------- 5) 序列号档案按物料筛
  lastStep = 'filter:序列号档案'
  await gotoPage('/base/serials')
  {
    const before = errors.length
    const okSelect = await openSelectByLabel(page.locator('body'), '物料')
    if (!okSelect) skipped('序列号档案找不到物料下拉')
    else {
      const picked = await pickVisibleOption()
      await page.waitForTimeout(1500)
      const n = await rowCount()
      check('序列号档案按物料筛选无报错', errors.length === before, picked ? `${picked} → ${n} 行` : '无可选项')
      await shot('m100-06-serials')
    }
  }

  // ---------------------------------------------------------- 6) 角色分配权限（permissionIds: string[]）
  lastStep = 'perm:角色管理'
  await gotoPage('/system/roles')
  {
    const n = await rowCount()
    if (n === 0) skipped('角色列表无数据')
    else {
      const btn = rows().first().locator('button').filter({ hasText: /权限/ }).first()
      if (!(await btn.count())) skipped('角色首行没有权限按钮')
      else {
        await btn.click()
        await waitOverlay()
        const opened = await anyOverlay()
        const nodes = opened ? await page.locator('.el-tree-node').count() : 0
        check('角色「分配权限」弹窗能开且权限树渲染', opened && nodes > 0, `${nodes} 个节点`)
        if (opened) await shot('m100-07-role-perm')
        await closeOverlay()
      }
    }
  }

  // ---------------------------------------------------------- 7) 用户分配角色（roleIds: string[]）
  lastStep = 'roles:用户管理'
  await gotoPage('/system/users')
  {
    const n = await rowCount()
    if (n === 0) skipped('用户列表无数据')
    else {
      // 角色是「编辑用户」弹窗里的 multiple 下拉（roleIds: string[]），不是行内按钮
      const btn = rows().first().locator('button').filter({ hasText: /^编辑$/ }).first()
      if (!(await btn.count())) skipped('用户首行没有编辑按钮')
      else {
        await btn.click()
        await waitOverlay()
        const dlg = page.locator('.el-dialog:visible').last()
        const opened = (await dlg.count()) > 0
        const roleItem = opened ? dlg.locator('.el-form-item').filter({ hasText: /角色/ }).first() : null
        const hasRoleSelect = roleItem ? (await roleItem.locator('.el-select').count()) > 0 : false
        check('用户「编辑」弹窗能开且带角色多选下拉（roleIds: string[]）', opened && hasRoleSelect)
        if (opened && hasRoleSelect) {
          await roleItem.locator('.el-select').first().click()
          await page.waitForTimeout(700)
          const picked = await pickVisibleOption()
          check('角色下拉能选出值', !!picked, picked || '无可见选项')
          await shot('m100-08-user-roles')
        }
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
  console.log(`\n==== M100 结果：${pass} OK / ${fail} FAIL / ${skip} SKIP ====`)
  process.exit(fail === 0 ? 0 : 1)
}
