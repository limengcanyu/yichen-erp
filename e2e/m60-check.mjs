import { chromium } from 'playwright-core'

// M60 回归：委外加工（docs/subcontracting-design.md）
// 关键断言：侧栏「委外加工」入口（坑 49 三处都要改）；新建抽屉能加成品行 + 组件行；
// 审核（草稿一动作通过）→ 发料 → 收货 → 关单；详情里三张子单与凭证号；子单号无双横线；无接口异常。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const SUPPLIER = '分析测试供应商'
const WAREHOUSE = 'MES 原料仓'
const FG = 'MAT-FAR-001'
const COMP = 'MAT-LT-005'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

const apiUrls = []
page.on('response', async r => {
  const u = r.url()
  if (u.includes('/purchase/subcontracts')) apiUrls.push(u.split('/api')[1].slice(0, 90))
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 80)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

/** Element Plus 下拉：必须挑「可见的那个 popper」再点项（坑 33） */
async function pick(scope, selectIndex, text) {
  await scope.locator('.el-select').nth(selectIndex).click()
  await page.waitForTimeout(350)
  const item = page.locator('.el-select-dropdown__item:visible', { hasText: text }).first()
  await item.click()
  await page.waitForTimeout(250)
}

async function confirmBox() {
  await page.waitForTimeout(300)
  await page.locator('.el-message-box__btns button.el-button--primary').last().click()
  await page.waitForTimeout(1200)
}

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 侧栏入口 ----
  const menu = page.locator('.el-menu-item', { hasText: '委外加工' }).first()
  check('侧栏有「委外加工」入口', (await menu.count()) > 0)
  if (await menu.count()) {
    if (!(await menu.isVisible())) {
      await page.locator('.el-sub-menu__title', { hasText: '采购管理' }).first().click()
      await page.waitForTimeout(600)
    }
    await menu.click()
    await page.waitForURL(u => u.pathname.includes('/purchase/subcontracts'), { timeout: 8000 })
  } else {
    await page.goto(BASE + '/purchase/subcontracts', { waitUntil: 'networkidle' })
  }
  await page.waitForTimeout(2000)
  check('路由落在 /purchase/subcontracts', page.url().includes('/purchase/subcontracts'), page.url())
  check('首屏调了列表接口', apiUrls.some(u => u.includes('/purchase/subcontracts')), apiUrls[0] || '无')

  // ---- 列表：真机造的历史单据 ----
  const rows = page.locator('.el-table__body tbody tr')
  const listText = flat(await page.locator('.el-card').first().innerText())
  check('列表有历史委外单 SC202612-001', listText.includes('SC202612-001'), listText.slice(0, 160))
  check('供应商名称已回填', listText.includes(SUPPLIER))
  check('成品摘要带编码与数量', listText.includes(FG), listText.slice(0, 200))
  check('加工费列显示 ¥50.00', listText.includes('50.00'))
  check('状态列有「已关单 / 已批准」', listText.includes('已关单') || listText.includes('已批准'))

  // ---- 新建：成品行 + 组件行 ----
  await page.getByRole('button', { name: '新建委外单' }).click()
  await page.waitForTimeout(800)
  const dialog = page.locator('.el-dialog:visible').first()
  check('新建抽屉打开', await dialog.isVisible())
  check('抽屉有「成品与组件」区块', flat(await dialog.innerText()).includes('成品与组件'))
  const compHint = flat(await dialog.locator('.comp-box').first().innerText().catch(() => ''))
  check('默认给一行空成品（物料未选）', (await dialog.locator('.el-table__body tbody tr').count()) >= 1)

  await pick(dialog, 0, SUPPLIER)
  await pick(dialog, 1, WAREHOUSE)
  // 成品物料是表格里第 3 个 select（前两个是供应商/仓库）
  await pick(dialog, 2, FG)
  await page.waitForTimeout(400)

  // 展开行加组件
  await dialog.locator('.el-table__expand-icon').first().click()
  await page.waitForTimeout(500)
  const compTable = dialog.locator('.comp-box')
  check('展开行出现组件清单', (await compTable.count()) > 0)
  await compTable.getByRole('button', { name: '+ 加组件' }).click()
  await page.waitForTimeout(400)
  await pick(compTable, 0, COMP)
  const compInputs = await compTable.locator('input').evaluateAll(els => els.map(e => e.value))
  check('组件行有物料与单位用量', compInputs.some(v => String(v).includes('1')), compInputs.slice(0, 6).join('|'))

  await page.screenshot({ path: 'e2e/m60-subcontract-form.png' })

  await page.getByRole('button', { name: '保存草稿' }).click()
  await page.waitForTimeout(2000)
  check('保存成功提示', (await page.locator('.el-message--success').count()) > 0)
  check('保存后抽屉关闭', (await page.locator('.el-dialog:visible').count()) === 0)
  await page.waitForTimeout(1000)

  // ---- 新单：审核（草稿一动作通过）----
  const firstRow = rows.filter({ hasText: '草稿' }).first()
  check('列表出现新建的草稿单', (await firstRow.count()) > 0)
  const newDocNo = (await firstRow.locator('td').first().innerText()).trim()
  await firstRow.getByRole('button', { name: '审核' }).click()
  await confirmBox()
  const afterApprove = flat(await rows.filter({ hasText: newDocNo }).first().innerText())
  check('审核后状态「已批准」', afterApprove.includes('已批准'), afterApprove.slice(0, 120))

  // ---- 详情：发料 ----
  await rows.filter({ hasText: newDocNo }).first().getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1500)
  const drawer = page.locator('.el-drawer:visible').first()
  check('详情抽屉打开', await drawer.isVisible())
  const drawerText = flat(await drawer.innerText())
  check('详情有成品进度 0/1', drawerText.includes('0/1'), drawerText.slice(0, 200))

  await drawer.getByRole('button', { name: '发料' }).click()
  await page.waitForTimeout(800)
  const opDialog = page.locator('.el-dialog:visible').first()
  check('发料弹窗列出待发组件', flat(await opDialog.innerText()).includes(COMP))
  await page.getByRole('button', { name: '确认发料' }).click()
  await page.waitForTimeout(2000)
  const afterIssue = flat(await drawer.innerText())
  check('发料后已发料金额 > 0', !afterIssue.includes('已发料金额¥0.00'), afterIssue.slice(0, 300))
  check('发料单号无双横线', /SCL\d{6}-\d{3}/.test(afterIssue), (afterIssue.match(/SCL\d+-*\d+/g) || []).join(','))

  // ---- 详情：收货 ----
  await drawer.getByRole('button', { name: '收货' }).click()
  await page.waitForTimeout(800)
  await page.getByRole('button', { name: '确认收货' }).click()
  await page.waitForTimeout(1200)
  await page.locator('.el-tab-pane:visible, .el-tabs__item', { hasText: '收货' }).first().click().catch(() => {})
  await page.waitForTimeout(1500)
  const afterReceive = flat(await drawer.innerText())
  check('收货后成品进度 1.00/1.00', afterReceive.includes('1.00/1.00'), afterReceive.slice(0, 200))
  check('收货单号无双横线', /SCR\d{6}-\d{3}/.test(afterReceive), (afterReceive.match(/SCR\d+-*\d+/g) || []).join(','))
  check('收货后「在供应商处」归零', afterReceive.includes('在供应商处¥0.00'), afterReceive.slice(200, 420))
  check('详情有发料凭证号', /PZ\d{8}-\d{3}/.test(afterReceive))

  // ---- 关单 ----
  await drawer.getByRole('button', { name: '关单' }).click()
  await confirmBox()
  const closed = flat(await page.locator('.el-card').first().innerText())
  check('关单后列表状态「已关单」', closed.includes('已关单'))

  await page.screenshot({ path: 'e2e/m60-subcontract.png', fullPage: true })
  check('截图已生成', true, 'e2e/m60-subcontract.png')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 ' + e.message)
}

check('无页面异常 / 无未预期接口错误', errors.length === 0, errors.slice(0, 3).join(' | '))
await browser.close()
console.log(`\nM60 回归：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
