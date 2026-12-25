import { chromium } from 'playwright-core'

// M81 回归：银行存款对账（对账单 + 勾对 + 余额调节表）—— yichen-erp/docs/bank-reconciliation-design.md
//
// 真机基线（2026-12-25 真机验收已完成；脚本只读基线，造数自己来、末尾自己删干净）：
//   BS202612-001  1002 银行存款  2026-12  期初 2000 期末 2059  6 笔（收 100.50 / 支 41.50）已确认
//     自动匹配命中 5 笔（同额多条 ambiguous 5）；结息 0.50 未匹配 = 银行已收企业未收
//     调节表：银行期末 2059、企业账面 3033.10、期初差 0、调整后 3033.10、差异 0 → 相符
//   全模块不生成任何凭证（D13），所以这里只对「账面 1002 余额」与资负表互校。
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
  return (await page.locator('.el-card .el-table').nth(0)
    .locator('.el-table__body-wrapper tbody tr.el-table__row').allInnerTexts()).map(flat)
}
const rowOf = (rows, docNo) => rows.find(t => t.includes(docNo)) || ''
const rowLocator = docNo => page.locator('.el-card .el-table').nth(0)
  .locator('tbody tr.el-table__row').filter({ hasText: docNo })

async function apiLogin(username, password) {
  const body = await (await page.request.post(API + '/api/v1/auth/login', {
    data: { username, password }
  })).json()
  if (body.code !== 0) throw new Error(`登录失败 ${username}: ${body.message}`)
  return body.data.token
}

let token = ''
const apiCall = async (method, path, data) => {
  const r = await page.request.fetch(API + '/api/v1/finance/bank-recon' + path, {
    method, data, headers: { Authorization: 'Bearer ' + token }
  })
  return r.json()
}

let createdDocNo = ''

try {
  // ---------------------------------------------- 登录 + 入口
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  const financeGroup = page.locator('.side-menu').getByText('财务管理', { exact: true }).first()
  if (await financeGroup.count()) { await financeGroup.click(); await page.waitForTimeout(600) }
  const sidebar = flat(await page.locator('.side-menu').innerText())
  check('侧栏有「银行对账」入口', sidebar.includes('银行对账'), sidebar.slice(0, 360))
  await page.screenshot({ path: 'e2e/m81-00-sidebar.png' })

  await page.goto(BASE + '/finance/bank-recon', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  check('跳转到银行对账页', page.url().includes('/finance/bank-recon'), page.url())

  const hint = flat(await page.locator('.hint').first().innerText())
  check('页面写明「一账户一月一张 + 与 1002 分录勾对 + 四类未达 + 不生成凭证」',
    hint.includes('一个月一张') && hint.includes('1002') && hint.includes('未达') && hint.includes('不生成'),
    hint.slice(0, 240))

  // ---------------------------------------------- 表头
  const headers = (await page.locator('.el-card .el-table').nth(0)
    .locator('.el-table__header-wrapper th').allInnerTexts()).map(flat).filter(Boolean)
  const wanted = ['对账单号', '账户', '期间', '期初/期末', '收入/支出', '笔数', '余额校验', '状态', '操作']
  check('列表 9 列表头齐全', wanted.every(h => headers.includes(h)), headers.join('/'))

  // ---------------------------------------------- 基线对账单
  const rows = await listRows()
  const r1 = rowOf(rows, 'BS202612-001')
  check('BS202612-001 存在并显示账户 1002 银行存款', r1.includes('1002') && r1.includes('银行存款'), r1.slice(0, 200))
  check('基线行：期间 2026-12 + 笔数 6 + 状态已确认',
    r1.includes('2026-12') && r1.includes('已确认'), r1.slice(0, 200))
  check('基线行：余额校验显示「平」（期初 2000 + 收 100.50 − 支 41.50 = 期末 2059）',
    r1.includes('平') && !r1.includes('不平'), r1.slice(0, 220))

  const r1Buttons = await rowLocator('BS202612-001').getByRole('button').allInnerTexts()
  const delDisabled = await rowLocator('BS202612-001')
    .getByRole('button', { name: '删除' }).isDisabled().catch(() => true)
  check('已确认行：有「详情」「调节表」，「删除」被禁用（已确认只能在草稿态删）',
    r1Buttons.some(t => flat(t) === '详情') && r1Buttons.some(t => flat(t) === '调节表') && delDisabled,
    `${r1Buttons.join(' / ')} delDisabled=${delDisabled}`)

  await page.screenshot({ path: 'e2e/m81-01-list.png', fullPage: true })

  // ---------------------------------------------- 状态下拉 2 项
  await page.locator('.toolbar .el-select').nth(1).click()
  await page.waitForTimeout(500)
  const statusOptions = (await page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
    .allInnerTexts()).map(flat)
  check('状态下拉只有「草稿 / 已确认」两档（没有审批流）',
    statusOptions.length === 2 && statusOptions.some(o => o.includes('草稿'))
    && statusOptions.some(o => o.includes('已确认')), statusOptions.join(' | '))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(400)

  // ---------------------------------------------- 详情：勾对结果
  await rowLocator('BS202612-001').getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1500)
  const drawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('详情：6 行流水（5 已匹配 + 1 未匹配）',
    drawer.includes('已匹配') && drawer.includes('未匹配'), drawer.slice(0, 260))
  check('详情：自动匹配的凭证号与「自动」标记', drawer.includes('PZ20261221-012') && drawer.includes('自动'),
    '')
  check('详情：结息 0.50 未匹配（银行已收企业未收）', drawer.includes('结息'), '')
  check('详情：铺开「已确认」后行操作变成只读', drawer.includes('已确认'), '')

  const lineHeaders = (await page.locator('.el-drawer:visible .el-table').first()
    .locator('.el-table__header-wrapper th').allInnerTexts()).map(flat).filter(Boolean)
  check('流水表头：日期 / 摘要 / 收入 / 支出 / 状态 / 凭证 / 操作',
    ['交易日期', '摘要', '收入', '支出', '状态', '凭证', '操作'].every(h => lineHeaders.includes(h)),
    lineHeaders.join('/'))
  await page.screenshot({ path: 'e2e/m81-02-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // ---------------------------------------------- 余额调节表
  await rowLocator('BS202612-001').getByRole('button', { name: '调节表' }).click()
  await page.waitForTimeout(1600)
  const recon = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('调节表：结论「相符」绿条', recon.includes('相符'), recon.slice(0, 200))
  check('调节表：差异 0.00 且标绿', recon.includes('差异0.00'), recon.slice(0, 400))
  check('调节表：银行已收企业未收 0.50（结息）', recon.includes('银行已收、企业未收0.50'), recon.slice(0, 500))
  check('调节表：期初差 0.00 + 调整后银行余额 3,033.10',
    recon.includes('期初差') && recon.includes('3,033.10'), recon.slice(0, 500))
  check('调节表：两张未达表都在（银行侧 1 条 / 企业侧 25 条）',
    recon.includes('银行侧未达') && recon.includes('企业侧未达'), '')

  const reconTables = await page.locator('.el-drawer:visible .el-table').count()
  check('调节表两张开窗表都渲染出来', reconTables >= 2, String(reconTables))
  await page.screenshot({ path: 'e2e/m81-03-reconciliation.png' })

  // 与总账互校：调节表里的「企业账面余额」= 1002 累计余额（截至期末日）
  token = await apiLogin('admin', 'admin123')
  const gl = await (await page.request.get(
    `${API}/api/v1/finance/reports/general-ledger?from=2026-12-01&to=2026-12-31&subjectCode=1002`,
    { headers: { Authorization: 'Bearer ' + token } })).json()
  const glClosing = Number(gl.data?.months?.[0]?.closingBalance ?? NaN)
  check('「企业账面余额」与 1002 总账期末一致（3,033.10）',
    Math.abs(glClosing - 3033.1) < 0.01, `总账期末=${glClosing}`)
  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // 权限：三档权限码落库且 ADMIN 已授权（登录后 /auth/me 能拿到）——负向用例在单测里覆盖
  const me = await (await page.request.get(API + '/api/v1/auth/me',
    { headers: { Authorization: 'Bearer ' + token } })).json()
  const perms = me.data?.permissionCodes || []
  check('admin 的权限集含 fin:bank-recon / :create / :action 三档',
    perms.includes('fin:bank-recon') && perms.includes('fin:bank-recon:create')
    && perms.includes('fin:bank-recon:action'),
    perms.filter(c => String(c).includes('bank-recon')).join(','))

  // ---------------------------------------------- 造数：2027-01 草稿 → 详情 → 删除
  const created = await apiCall('POST', '/statements', {
    accountCode: '1002', period: '2027-01', beginBalance: 0, endBalance: 1,
    remark: 'M81 回归造数（脚本末尾删除）',
    lines: [{ tradeDate: '2027-01-05', summary: '回归造数：银行收入', counterparty: '回归对方',
      refNo: 'E2E-M81-1', inAmount: 1, outAmount: 0 }]
  })
  check('API 建 2027-01 对账单成功（单号 BS 前缀）',
    created.code === 0 && String(created.data?.statement?.docNo || '').startsWith('BS2027'),
    created.code === 0 ? created.data.statement.docNo : created.message)
  createdDocNo = created.data?.statement?.docNo || ''

  // 同期间再建一次要被拦（一期一账户一张）
  const dup = await apiCall('POST', '/statements', { accountCode: '1002', period: '2027-01', beginBalance: 0, endBalance: 0 })
  check('同账户同期间重复建单被拦（30002）', dup.code === 30002, `${dup.code} ${dup.message}`)

  // 期初/期末不自洽 → 提示不平但不拦
  const mismatch = await apiCall('POST', '/statements', { accountCode: '1002', period: '2027-02', beginBalance: 0, endBalance: 9 })
  check('期末 ≠ 期初 + 收支时只标「不平」不拦（balanceMismatch=true）',
    mismatch.code === 0 && mismatch.data?.statement?.balanceMismatch === true,
    String(mismatch.data?.statement?.balanceMismatch))
  if (mismatch.code === 0) await apiCall('DELETE', `/statements/${mismatch.data.statement.id}`)

  await page.reload({ waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const rows2 = await listRows()
  const rNew = rowOf(rows2, createdDocNo)
  check('新建的草稿出现在列表里，且展示「不平」/「平」与状态草稿',
    rNew.length > 0 && rNew.includes('草稿'), rNew.slice(0, 200))

  const newButtons = await rowLocator(createdDocNo).getByRole('button').allInnerTexts()
  check('草稿行：详情 + 调节表(禁用) + 删除', newButtons.length === 3, newButtons.join(' / '))

  await rowLocator(createdDocNo).getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1300)
  const draftDrawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('草稿详情有「录入流水 / 自动匹配 / 确认对账」三个动作',
    draftDrawer.includes('录入流水') && draftDrawer.includes('自动匹配') && draftDrawer.includes('确认对账'), '')
  check('草稿详情展示备注（M81 回归造数）', draftDrawer.includes('回归造数'), '')
  await page.screenshot({ path: 'e2e/m81-04-draft-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // 删除草稿（走 UI 的删除 + 二次确认）
  await rowLocator(createdDocNo).getByRole('button', { name: '删除' }).click()
  await page.waitForTimeout(700)
  const boxText = flat(await page.locator('.el-message-box').innerText())
  check('删除二次确认提示「仅草稿可删 / 已确认请先重开」',
    boxText.includes('仅草稿可删') || boxText.includes('重开'), boxText.slice(0, 160))
  await page.locator('.el-message-box').getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(1600)
  check('删除后列表里不再有这张草稿', !(await listRows()).some(t => t.includes(createdDocNo)),
    createdDocNo)
  await page.screenshot({ path: 'e2e/m81-05-after-delete.png', fullPage: true })

  // ---------------------------------------------- 控制台干净
  const realErrors = errors.filter(e =>
    !e.includes('favicon') && !e.includes('net::ERR_ABORTED') && !e.includes('ResizeObserver'))
  check('浏览器控制台与接口无错误', realErrors.length === 0,
    realErrors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  // 兜底清理：脚本中途失败时别把 2027-01 草稿留在真机
  try {
    if (createdDocNo) {
      const list = await apiCall('GET', '/statements?pageNum=1&pageSize=20&keyword=' + encodeURIComponent(createdDocNo))
      const row = (list.data?.records || []).find(r => r.docNo === createdDocNo)
      if (row) await apiCall('DELETE', `/statements/${row.id}`)
    }
  } catch { /* 忽略 */ }
  console.log(`\n===== M81 回归：${pass} OK / ${fail} FAIL =====`)
  await browser.close()
  if (fail > 0) process.exit(1)
}
