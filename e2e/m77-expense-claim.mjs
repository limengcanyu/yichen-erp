import { chromium } from 'playwright-core'

// M77 回归：期间费用报销单 —— yichen-erp/docs/expense-claim-design.md
// 真机数据基线（2026-12-25 造数，claim_date = 2026-12-24）：
//   EX20261225-001 张三 挂账 500（6602 300 + 6602 200）→ 审核 PZ20261225-001（借 6602 500 / 贷 2241 500）
//                   → 付款 PZ20261225-004（借 2241 500 / 贷 1002 500），状态 PAID
//   EX20261225-002 李四 银行 150（6601）→ PZ20261225-002 借 6601 / 贷 1002，审核即 PAID
//   EX20261225-003 王五 现金 80（6603）→ PZ20261225-003 借 6603 / 贷 1001，审核即 PAID
//   EX20261225-005 审批冒烟 挂账 120（6602）——真机配了「费用报销单审批（M77 验收）」规则（1 步 / 超级管理员），
//                   test_approver 提交 → admin 审批（C7 不能自审）→ APPROVED + PZ20261225-005 借 6602 120 / 贷 2241 120,
//                   state 接口 records 1 条 APPROVED（系统管理员 / 票据齐全，同意）
// 现金流量表（直接法）2026-12：「支付其他与经营活动有关的现金」−730（150+80+500），unmapped 空，balanced
// 关键断言：
//  1) 侧栏「费用报销」入口（坑 49：侧栏真值手写在 layout/Index.vue）
//  2) 页面顶部写明「不拆税额」与「审核后不可撤销」（D10 / D13）
//  3) 列表 3 行、两张凭证号同格展示、状态「已付款」
//  4) 详情抽屉有明细 2 行与审批留痕
//  5) 「只看待审批」筛选后为空（3 张都已付款）
//  6) 新建抽屉的费用科目下拉只含 66xx：不含 6401 主营业务成本、5001 生产成本（D2）
//  7) 新建 → 保存 → 列表出现 → 删除，全链路通
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1680, height: 1300 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

/** 列表行（第一张 el-table 的 body 行） */
async function listRows() {
  return (await page.locator('.el-table').nth(0)
    .locator('.el-table__body-wrapper tbody tr.el-table__row').allInnerTexts()).map(flat)
}

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 进入页面
  await page.goto(BASE + '/finance/expense', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('跳转到费用报销页', page.url().includes('/finance/expense'), page.url())

  const sidebar = flat(await page.locator('.side-menu').innerText())
  check('侧栏有「费用报销」入口', sidebar.includes('费用报销'), sidebar.slice(0, 200))

  // ---------------------------------------------- 页面提示（D10 / D13）
  const alerts = (await page.locator('.el-alert').allInnerTexts()).map(flat)
  check('提示写明「不拆税额」', alerts.some(t => t.includes('不拆税额')), alerts.join(' | ').slice(0, 220))
  check('提示写明「66 开头期间费用」', alerts.some(t => t.includes('66开头')), '')
  check('提示点名排除 6401', alerts.some(t => t.includes('6401')), '')
  check('提示写明「审核后不可撤销」', alerts.some(t => t.includes('不可撤销')), '')

  // ---------------------------------------------- 列表
  const rows = await listRows()
  check('列表 4 行', rows.length === 4, String(rows.length))
  const r5 = rows.find(t => t.includes('EX20261225-005')) || ''
  check('005 走审批流后已审核（非已付款）',
    r5.includes('审批冒烟') && r5.includes('已审核') && !r5.includes('已付款'), r5.slice(0, 170))
  check('005 只有记账凭证、无付款凭证',
    r5.includes('PZ20261225-005') && r5.includes('¥120.00'), r5.slice(-110))
  const r1 = rows.find(t => t.includes('EX20261225-001')) || ''
  const r2 = rows.find(t => t.includes('EX20261225-002')) || ''
  const r3 = rows.find(t => t.includes('EX20261225-003')) || ''
  check('001 张三 / 挂账 / ¥500.00',
    r1.includes('张三') && r1.includes('挂账待付款') && r1.includes('¥500.00'), r1.slice(0, 160))
  check('001 两张凭证号同格', r1.includes('PZ20261225-001') && r1.includes('PZ20261225-004'), r1.slice(-120))
  check('001 状态已付款', r1.includes('已付款'), r1.slice(-60))
  check('002 李四 / 银行转账 / ¥150.00',
    r2.includes('李四') && r2.includes('银行转账') && r2.includes('¥150.00'), r2.slice(0, 160))
  check('002 只有一张凭证（直接付现无付款凭证）',
    r2.includes('PZ20261225-002') && !r2.includes('PZ20261225-004'), r2.slice(-100))
  check('003 王五 / 现金支付 / ¥80.00',
    r3.includes('王五') && r3.includes('现金支付') && r3.includes('¥80.00'), r3.slice(0, 160))

  await page.screenshot({ path: 'e2e/m77-01-expense-list.png', fullPage: true })

  // ---------------------------------------------- 详情抽屉
  await page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
    .filter({ hasText: 'EX20261225-001' }).getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1200)
  const drawer = page.locator('.el-drawer:visible').last()
  const drawerText = flat(await drawer.innerText())
  check('详情抽屉打开', drawerText.includes('报销单详情'), drawerText.slice(0, 120))
  check('详情含报销人与金额', drawerText.includes('张三') && drawerText.includes('¥500.00'), '')
  check('详情明细 2 行（机票 / 住宿）',
    drawerText.includes('北京出差机票') && drawerText.includes('北京出差住宿'), '')
  check('详情显示记账与付款凭证',
    drawerText.includes('PZ20261225-001') && drawerText.includes('PZ20261225-004'), '')
  check('001 无审批留痕（该单提交时真机还没配规则，直接审核）',
    !drawerText.includes('审批记录'), drawerText.includes('审批记录') ? '出现了审批记录' : '')
  await page.screenshot({ path: 'e2e/m77-02-expense-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // 005 是唯一走过审批流的单：详情必须出现「审批记录」时间线
  await page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
    .filter({ hasText: 'EX20261225-005' }).getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1300)
  const flowDrawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('005 详情出现「审批记录」', flowDrawer.includes('审批记录'), flowDrawer.slice(-200))
  check('005 显示规则名', flowDrawer.includes('费用报销单审批'), '')
  check('005 显示第 1 步「财务审核」与已通过',
    flowDrawer.includes('第1步') && flowDrawer.includes('财务审核') && flowDrawer.includes('已通过'), '')
  check('005 显示审批人「系统管理员」与意见',
    flowDrawer.includes('系统管理员') && flowDrawer.includes('票据齐全'), '')
  await page.screenshot({ path: 'e2e/m77-03-expense-approval.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 只看待审批
  await page.locator('.el-checkbox').filter({ hasText: '只看待审批' }).click()
  await page.waitForTimeout(1200)
  const submittedRows = await listRows()
  check('只看待审批 → 0 行（4 张都已审核/已付款）', submittedRows.length === 0, String(submittedRows.length))
  const emptyText = flat(await page.locator('.el-table').nth(0).locator('.el-table__empty-block').innerText().catch(() => ''))
  check('空态显示「暂无数据」', emptyText.includes('暂无数据'), emptyText)
  await page.locator('.el-checkbox').filter({ hasText: '只看待审批' }).click()
  await page.waitForTimeout(1200)

  // ---------------------------------------------- 新建抽屉：科目下拉只含 66xx（D2）
  await page.getByRole('button', { name: '新建报销单' }).click()
  await page.waitForTimeout(900)
  const formDrawer = page.locator('.el-drawer:visible').last()
  check('新建抽屉打开', flat(await formDrawer.innerText()).includes('新建报销单'), '')

  await formDrawer.locator('.el-table tbody tr').first().locator('.el-select').first().click()
  await page.waitForTimeout(500)
  const optionTexts = (await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').allInnerTexts()).map(flat)
  check('科目下拉有 6602 管理费用', optionTexts.some(t => t.includes('6602')), optionTexts.join(' | ').slice(0, 200))
  check('科目下拉不含 6401 主营业务成本（D2）',
    !optionTexts.some(t => t.includes('6401')), optionTexts.join(' | ').slice(0, 200))
  check('科目下拉不含 5001 生产成本（坑 66）',
    !optionTexts.some(t => t.includes('5001')), '')
  // 选回默认 6602
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').first().click()
  await page.waitForTimeout(300)

  // 填报销人 + 金额，保存
  await formDrawer.locator('input[placeholder="填写姓名（本期不接员工档案）"]').fill('赵六')
  await formDrawer.locator('.el-table .el-input-number input').first().fill('66.5')
  await formDrawer.locator('.el-table .el-input-number input').first().blur()
  await page.waitForTimeout(300)
  const totalText = flat(await formDrawer.innerText())
  check('抽屉合计随明细变化（¥66.50）', totalText.includes('¥66.50'), totalText.slice(0, 160))
  await formDrawer.getByRole('button', { name: '保存草稿' }).click()
  await page.waitForTimeout(1500)

  const afterSave = await listRows()
  const drafted = afterSave.find(t => t.includes('赵六')) || ''
  check('新单出现在列表且状态草稿', drafted.includes('赵六') && drafted.includes('草稿'), drafted.slice(0, 160))
  check('新单金额 ¥66.50', drafted.includes('¥66.50'), drafted.slice(0, 160))

  // 删除（草稿可删）
  await page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
    .filter({ hasText: '赵六' }).getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(400)
  await page.locator('.el-message-box__btns button.el-button--primary').click()
  await page.waitForTimeout(1400)
  const afterDelete = await listRows()
  check('删除后列表回到 4 行', afterDelete.length === 4, String(afterDelete.length))
  check('赵六已不在列表', !afterDelete.some(t => t.includes('赵六')), '')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  await browser.close()
}

console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
if (errors.length) {
  console.log('页面错误：')
  errors.slice(0, 12).forEach(e => console.log('  ' + e))
}
process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
