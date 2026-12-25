import { chromium } from 'playwright-core'

// M78 回归：期间费用报销单红冲联动 —— yichen-erp/docs/expense-reversal-design.md
// 真机数据基线（2026-12-25 真机验收已完成）：
//   EX20261225-001 挂账 500 已付款 → 已红冲：PZ20261225-001 记账 / PZ20261225-004 付款 /
//                    PZ20261225-007 付款红冲 / PZ20261225-008 费用红冲
//   EX20261225-002 银行 150 已付款（未红冲）
//   EX20261225-003 现金 80 已付款（未红冲）
//   EX20261225-005 挂账 120 已审核 → 已红冲：PZ20261225-006 费用红冲（无付款红冲，因为没付过款）
//   现金流量表 2026-12「支付其他与经营活动有关的现金」−230（原 −730，红冲 001 回流 500）
//
// 造数必须脚本自己做：红冲是终态、只能执行一次，不能依赖「某张单还没被红冲」。
// 关键断言（22 项）：
//   1) 侧栏入口、顶部提示已改写（不再说「审核后不可撤销」，说明红冲不改历史期间）
//   2) 状态下拉有「已红冲」；列表里已红冲单显示标签 + 三段凭证、没有红冲/付款按钮
//   3) 详情抽屉出现「红冲记录」区块（日期 / 原因 / 两张红冲凭证号）
//   4) 前端必填：原因空着点确认必须被拦，接口不能被调用
//   5) 完整链路：接口造数（test_approver 提交 → admin 审批）→ UI 红冲 → 行变已红冲 → 详情留痕
//   6) 现金流量表页面「支付其他与经营活动有关的现金」= −230
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://localhost:18080'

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
      // 红冲失败是脚本故意制造的（原因必填由前端拦，走不到接口），这里只记真错误
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

async function listRows() {
  return (await page.locator('.el-table').nth(0)
    .locator('.el-table__body-wrapper tbody tr.el-table__row').allInnerTexts()).map(flat)
}

function rowOf(rows, docNo) {
  return rows.find(t => t.includes(docNo)) || ''
}

/** 用 Node 侧 request 直调接口（绕开浏览器 CORS），造验收数据 */
async function apiLogin(username, password) {
  const res = await page.request.post(API + '/api/v1/auth/login', {
    data: { username, password }
  })
  const body = await res.json()
  if (body.code !== 0) throw new Error(`登录失败 ${username}: ${body.message}`)
  return body.data.token
}

let createdDocNo = ''

try {
  // ---------------------------------------------- 登录（UI）
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  await page.goto(BASE + '/finance/expense', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('跳转到费用报销页', page.url().includes('/finance/expense'), page.url())

  const sidebar = flat(await page.locator('.side-menu').innerText())
  check('侧栏有「费用报销」入口', sidebar.includes('费用报销'), sidebar.slice(0, 160))

  // ---------------------------------------------- 顶部提示改写
  const alerts = (await page.locator('.el-alert').allInnerTexts()).map(flat)
  const topAlert = alerts[0] || ''
  check('顶部提示不再说「审核后不可撤销」', !topAlert.includes('审核后不可撤销'), topAlert.slice(0, 160))
  check('顶部提示写明可以红冲 + 原期间不动',
    topAlert.includes('红冲') && topAlert.includes('历史期间'), topAlert.slice(0, 200))

  // ---------------------------------------------- 状态筛选有「已红冲」
  await page.locator('.toolbar .el-select').first().click()
  await page.waitForTimeout(500)
  const statusOptions = (await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').allInnerTexts()).map(flat)
  check('状态下拉含「已红冲」', statusOptions.some(t => t.includes('已红冲')), statusOptions.join(' | ').slice(0, 160))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(400)

  // ---------------------------------------------- 列表：已红冲单
  const rows = await listRows()
  const r1 = rowOf(rows, 'EX20261225-001')
  const r5 = rowOf(rows, 'EX20261225-005')
  const r2 = rowOf(rows, 'EX20261225-002')
  check('001 状态「已红冲」', r1.includes('已红冲'), r1.slice(0, 180))
  check('001 凭证列三段（记账 / 付款 / 红冲）',
    r1.includes('PZ20261225-001') && r1.includes('PZ20261225-004') && r1.includes('红冲') && r1.includes('PZ20261225-008'),
    r1.slice(-160))
  const r1Buttons = await page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
    .filter({ hasText: 'EX20261225-001' }).getByRole('button').allInnerTexts()
  check('001 已红冲后只剩「详情」按钮（没有红冲 / 付款）',
    r1Buttons.length === 1 && flat(r1Buttons[0]) === '详情', r1Buttons.join(' / '))
  check('005 已红冲且只有一张红冲凭证', r5.includes('已红冲') && r5.includes('PZ20261225-006'), r5.slice(-140))
  check('002 仍可红冲（未红冲的已付款单有「红冲」按钮）',
    (await page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
      .filter({ hasText: 'EX20261225-002' }).getByRole('button', { name: '红冲' }).count()) === 1,
    r2.slice(0, 120))

  await page.screenshot({ path: 'e2e/m78-01-reversed-list.png', fullPage: true })

  // ---------------------------------------------- 详情抽屉：红冲记录区块
  await page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
    .filter({ hasText: 'EX20261225-001' }).getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1300)
  const drawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('详情出现「红冲记录」区块', drawer.includes('红冲记录'), drawer.slice(-260))
  check('红冲区块显示两张红冲凭证',
    drawer.includes('PZ20261225-007') && drawer.includes('PZ20261225-008'), '')
  check('红冲区块显示原因', drawer.includes('出差行程取消'), drawer.slice(-160))
  check('红冲区块有「红冲不是作废」提示', drawer.includes('红冲不是作废') && drawer.includes('历史期间数字不变'), '')
  await page.screenshot({ path: 'e2e/m78-02-reversed-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // ---------------------------------------------- 造数：test_approver 建单提交 → admin 审批
  const today = new Date().toISOString().slice(0, 10)
  const approverToken = await apiLogin('test_approver', 'admin123')
  const adminToken = await apiLogin('admin', 'admin123')

  const createRes = await page.request.post(API + '/api/v1/finance/expense-claims', {
    headers: { Authorization: 'Bearer ' + approverToken },
    data: {
      claimDate: today,
      claimantName: 'M78回归',
      deptName: '财务部',
      expenseType: 'OFFICE',
      payMethod: 'UNPAID',
      items: [{ subjectCode: '6602', amount: 175.7, summary: 'M78 红冲回归造数' }]
    }
  })
  const created = await createRes.json()
  if (created.code !== 0) throw new Error('造数建单失败：' + created.message)
  const claimId = created.data.id
  createdDocNo = created.data.docNo

  const submitRes = await page.request.post(`${API}/api/v1/finance/expense-claims/${claimId}/submit`, {
    headers: { Authorization: 'Bearer ' + approverToken }
  })
  const submitted = await submitRes.json()
  if (submitted.code !== 0) throw new Error('造数提交失败：' + submitted.message)

  // 真机配了 EXPENSE_CLAIM 审批规则：有在途流程时 admin 走审批（C7 禁止自审，所以必须换人提交）
  const detailAfterSubmit = await (await page.request.get(`${API}/api/v1/finance/expense-claims/${claimId}`, {
    headers: { Authorization: 'Bearer ' + adminToken }
  })).json()
  if (detailAfterSubmit.data.claim.status === 'SUBMITTED') {
    const approveRes = await (await page.request.post(`${API}/api/v1/finance/expense-claims/${claimId}/approve`, {
      headers: { Authorization: 'Bearer ' + adminToken }
    })).json()
    if (approveRes.code !== 0) throw new Error('造数审批失败：' + approveRes.message)
  }
  const afterApprove = await (await page.request.get(`${API}/api/v1/finance/expense-claims/${claimId}`, {
    headers: { Authorization: 'Bearer ' + adminToken }
  })).json()
  check('造数单已到 APPROVED（挂账待付款）', afterApprove.data.claim.status === 'APPROVED',
    afterApprove.data.claim.status + ' / ' + createdDocNo)

  // ---------------------------------------------- UI 红冲：原因空必须被拦
  await page.reload({ waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const rowNew = page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
    .filter({ hasText: createdDocNo })
  check('造数单出现在列表里', (await rowNew.count()) === 1, createdDocNo)

  await rowNew.getByRole('button', { name: '红冲' }).click()
  await page.waitForTimeout(800)
  const reverseDialog = page.locator('.el-dialog:visible').last()
  const dialogText = flat(await reverseDialog.innerText())
  check('红冲弹窗打开并说明「原凭证仍有效 / 历史期间数字不变」',
    dialogText.includes('红冲报销单') && dialogText.includes('历史期间数字不变'), dialogText.slice(0, 200))

  // 原因空着点确认 → ElMessage 警告，弹窗不关、接口不被调用
  await reverseDialog.getByRole('button', { name: '确认红冲' }).click()
  await page.waitForTimeout(700)
  const warn = flat(await page.locator('.el-message').last().innerText().catch(() => ''))
  check('原因空着点确认被前端拦住', warn.includes('原因必填'), warn)
  check('被拦后弹窗仍打开', await reverseDialog.isVisible(), '')

  // 填原因 → 确认
  await reverseDialog.locator('textarea').fill('金额录错，红冲重报')
  await reverseDialog.getByRole('button', { name: '确认红冲' }).click()
  await page.waitForTimeout(2000)

  const rowsAfter = await listRows()
  const reversedRow = rowOf(rowsAfter, createdDocNo)
  check('红冲后该行变「已红冲」', reversedRow.includes('已红冲'), reversedRow.slice(0, 160))
  check('该行凭证列出现红冲凭证号', reversedRow.includes('红冲PZ'), reversedRow.slice(-140))
  check('红冲后「红冲」按钮消失',
    (await page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
      .filter({ hasText: createdDocNo }).getByRole('button', { name: '红冲' }).count()) === 0, '')
  await page.screenshot({ path: 'e2e/m78-03-reverse-dialog.png', fullPage: true })

  // 详情抽屉确认留痕
  await page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
    .filter({ hasText: createdDocNo }).getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1300)
  const newDrawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('新红冲单详情有「红冲记录」与原因',
    newDrawer.includes('红冲记录') && newDrawer.includes('金额录错，红冲重报'), newDrawer.slice(-220))
  check('新红冲单详情付款红冲凭证显示「无」（挂账未付款）',
    newDrawer.includes('付款红冲凭证') && newDrawer.includes('无'), '')
  await page.screenshot({ path: 'e2e/m78-04-new-reversed-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 现金流量表页面
  await page.goto(BASE + '/finance/cash-flow', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2000)
  const cashText = flat(await page.locator('body').innerText())
  // 取包含该项目的整行文本，避免被侧栏等其它数字干扰
  const otherRow = (await page.locator('tr, .cf-row, .el-table__row').allInnerTexts())
    .map(flat).find(t => t.includes('支付其他与经营活动有关的现金')) || ''
  check('现金流量表「支付其他与经营活动有关的现金」= −230',
    cashText.includes('支付其他与经营活动有关的现金') && otherRow.includes('230'),
    otherRow.slice(0, 160))
  check('现金流量表无「未映射」告警', !cashText.includes('未映射科目'), '')
  await page.screenshot({ path: 'e2e/m78-05-cash-flow.png', fullPage: true })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  await browser.close()
}

console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
if (createdDocNo) console.log(`本轮造数单：${createdDocNo}（终态 REVERSED，留作验收数据）`)
if (errors.length) {
  console.log('页面错误：')
  errors.slice(0, 12).forEach(e => console.log('  ' + e))
}
process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
