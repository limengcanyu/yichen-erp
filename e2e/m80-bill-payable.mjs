import { chromium } from 'playwright-core'

// M80 回归：应付票据（开票登记 + 到期付款 / 退票）—— yichen-erp/docs/bill-payable-design.md
//
// 真机基线（2026-12-25 真机验收已完成，脚本只读基线、造数自己来）：
//   BP20261225-001 分析测试供应商  12.80 BANK_ACCEPT ISSUED→PAID        PZ20261225-027 开票 / PZ20261225-030 付款
//   BP20261225-002 分析测试供应商  60.00 COMMERCIAL  ISSUED→DISHONORED  PZ20261225-028 开票 / PZ20261225-031 退票（新应付 YF20261225-001）
//   BP20261225-003 分析测试供应商 108.00 BANK_ACCEPT ISSUED（留在已开票） PZ20261225-029 开票
//   2201 应付票据余额 108（贷）；现金流「购买商品支付」含付款 12.80；间接法 diff=0。
//
// 造数自己来：新建票要从「未结应付」里挑一张核销，脚本用 payable-options 现取，因此可重复执行。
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
  return (await page.locator('.el-table').nth(0)
    .locator('.el-table__body-wrapper tbody tr.el-table__row').allInnerTexts()).map(flat)
}
const rowOf = (rows, docNo) => rows.find(t => t.includes(docNo)) || ''
const rowLocator = docNo => page.locator('.el-table').nth(0).locator('tbody tr.el-table__row')
  .filter({ hasText: docNo })

async function apiLogin(username, password) {
  const body = await (await page.request.post(API + '/api/v1/auth/login', {
    data: { username, password }
  })).json()
  if (body.code !== 0) throw new Error(`登录失败 ${username}: ${body.message}`)
  return body.data.token
}

function todayStr() {
  const d = new Date()
  const p = n => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

let newDocNo = ''

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 入口与页面
  const financeGroup = page.locator('.side-menu').getByText('财务管理', { exact: true }).first()
  if (await financeGroup.count()) { await financeGroup.click(); await page.waitForTimeout(600) }
  const sidebar = flat(await page.locator('.side-menu').innerText())
  check('侧栏有「应付票据」入口', sidebar.includes('应付票据'), sidebar.slice(0, 320))
  await page.screenshot({ path: 'e2e/m80-00-sidebar.png' })

  await page.goto(BASE + '/finance/bill-payables', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('跳转到应付票据页', page.url().includes('/finance/bill-payables'), page.url())

  const hint = flat(await page.locator('.hint').first().innerText())
  check('页面写明「借 2202 / 贷 2201 + 付款借 2201 / 贷 1002 + 终态」',
    hint.includes('2202') && hint.includes('2201') && hint.includes('1002') && hint.includes('终态'),
    hint.slice(0, 220))

  // ---------------------------------------------- 表头
  const headers = (await page.locator('.el-table').nth(0)
    .locator('.el-table__header-wrapper th').allInnerTexts()).map(flat).filter(Boolean)
  const wanted = ['票据单号', '票号', '供应商', '类型', '到期日', '票面金额', '状态', '凭证', '操作']
  check('列表 9 列表头齐全', wanted.every(h => headers.includes(h)), headers.join('/'))

  // ---------------------------------------------- 三张基线票
  const rows = await listRows()
  const r1 = rowOf(rows, 'BP20261225-001')
  const r2 = rowOf(rows, 'BP20261225-002')
  const r3 = rowOf(rows, 'BP20261225-003')

  check('BP-001 已付款 + 付款凭证 PZ20261225-030',
    r1.includes('已付款') && r1.includes('PZ20261225-030'), r1.slice(0, 200))
  check('BP-002 已退票 + 退票凭证 PZ20261225-031',
    r2.includes('已退票') && r2.includes('PZ20261225-031'), r2.slice(0, 200))
  check('BP-003 已开票 + 开票凭证 PZ20261225-029',
    r3.includes('已开票') && r3.includes('PZ20261225-029'), r3.slice(0, 200))
  check('商业承兑类型显示中文「商业承兑」', r2.includes('商业承兑'), r2.slice(0, 120))

  const r1Buttons = await rowLocator('BP20261225-001').getByRole('button').allInnerTexts()
  check('终态行只剩「详情」（没有「处理」下拉）',
    r1Buttons.length === 1 && flat(r1Buttons[0]) === '详情', r1Buttons.join(' / '))

  await page.screenshot({ path: 'e2e/m80-01-list.png', fullPage: true })

  // ---------------------------------------------- 状态筛选 3 项
  await page.locator('.toolbar .el-select').first().click()
  await page.waitForTimeout(500)
  const statusOptions = (await page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
    .allInnerTexts()).map(flat)
  check('状态下拉含 3 个状态',
    ['已开票', '已付款', '已退票'].every(t => statusOptions.some(o => o.includes(t))),
    statusOptions.join(' | ').slice(0, 160))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(400)

  // ---------------------------------------------- 只看逾期：真机这批票都未到期
  await page.locator('.toolbar .el-checkbox').first().click()
  await page.waitForTimeout(1200)
  check('勾选「只看逾期」后为空（基线票到期日都在 2027 年）', (await listRows()).length === 0,
    String((await listRows()).length))
  await page.locator('.toolbar .el-checkbox').first().click()
  await page.waitForTimeout(1200)

  // ---------------------------------------------- 详情：退票连带
  await rowLocator('BP20261225-002').getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1200)
  let drawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('退票详情有处理记录区块', drawer.includes('处理记录'), drawer.slice(-260))
  check('退票详情：原因 + 新开应付 YF20261225-001',
    drawer.includes('余额不足') && drawer.includes('YF20261225-001'), drawer.slice(-260))
  check('退票详情提示「不回滚原核销」', drawer.includes('不回滚'), '')
  check('退票详情：处理方式「已退票」+ 凭证 PZ20261225-031',
    drawer.includes('已退票') && drawer.includes('PZ20261225-031'), drawer.slice(-260))
  await page.screenshot({ path: 'e2e/m80-02-dishonor-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 详情：付款
  await rowLocator('BP20261225-001').getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1200)
  drawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('付款详情：付款日 + 开票凭证 PZ20261225-027 + 付款凭证 PZ20261225-030',
    drawer.includes(todayStr()) && drawer.includes('PZ20261225-027') && drawer.includes('PZ20261225-030'),
    drawer.slice(-260))
  check('付款详情：核销应付 YF20261216-003', drawer.includes('YF20261216-003'), '')
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 报表（造数前：2201 = 108）
  const token = await apiLogin('admin', 'admin123')
  const today = todayStr()
  const bs = await (await page.request.get(
    `${API}/api/v1/finance/reports/balance-sheet?asOf=${today}`,
    { headers: { Authorization: 'Bearer ' + token } })).json()
  const billPayableRow = (bs.data?.rows || []).find(r => r.name === '应付票据')
  // 与 2201 总账期末互校，而不是写死数字：脚本可重复执行（每次造数都会改变余额）
  const gl = await (await page.request.get(
    `${API}/api/v1/finance/reports/general-ledger?from=${today.slice(0, 7)}-01&to=${today}&subjectCode=2201`,
    { headers: { Authorization: 'Bearer ' + token } })).json()
  const glClosing = Number(gl.data?.months?.[0]?.closingBalance ?? -1)
  check('资产负债表「应付票据」与 2201 总账期末一致',
    billPayableRow && glClosing > 0 && Number(billPayableRow.endAmount) === glClosing,
    `资负表=${billPayableRow ? billPayableRow.endAmount : '无此行'} 总账=${glClosing}`)
  check('资产负债表 balanced = true', bs.data?.balanced === true, String(bs.data?.balanced))

  const cf = await (await page.request.get(
    `${API}/api/v1/finance/reports/cash-flow?from=${today.slice(0, 7)}-01&to=${today}`,
    { headers: { Authorization: 'Bearer ' + token } })).json()
  const cfRows = cf.data?.sections?.flatMap(s => s.rows) || []
  const purchasePaid = cfRows.find(r => r.item === '购买商品、接受劳务支付的现金')
  // 支付类项目在报表里是负数；该行还含历史采购付款，所以判「至少含这笔 12.80」而不是等值
  check('现金流「购买商品支付」已含票据付款 12.80（该行为负数）',
    purchasePaid && Number(purchasePaid.amount) <= -12.8,
    purchasePaid ? String(purchasePaid.amount) : '无此行')
  check('现金流无未映射科目', !cf.data?.unmapped || cf.data.unmapped.length === 0,
    JSON.stringify(cf.data?.unmapped || []))
  check('间接法与直接法 diff = 0（2201 已进 AP_CODES）',
    cf.data?.indirect && Number(cf.data.indirect.diff) === 0,
    String(cf.data?.indirect?.diff))

  // ---------------------------------------------- 造数：开一张新票
  const options = await (await page.request.get(
    `${API}/api/v1/finance/bill-payables/payable-options`,
    { headers: { Authorization: 'Bearer ' + token } })).json()
  const candidates = (options.data || []).filter(ap =>
    Number(ap.amount || 0) - Number(ap.settledAmount || 0) >= 50)

  if (candidates.length > 0) {
    const ap = candidates[0]
    const due = new Date(Date.now() + 60 * 86400000).toISOString().slice(0, 10)
    const created = await (await page.request.post(API + '/api/v1/finance/bill-payables', {
      headers: { Authorization: 'Bearer ' + token },
      data: {
        supplierId: ap.supplierId,
        supplierName: 'M80回归供应商',
        billType: 'BANK_ACCEPT',
        billNo: 'M80-E2E-' + Date.now(),
        payee: 'M80回归供应商',
        acceptor: '回归测试银行',
        issueDate: today,
        dueDate: due,
        amount: 50,
        payableId: ap.id,
        remark: 'M80 浏览器回归造数'
      }
    })).json()
    if (created.code !== 0) throw new Error('造数失败：' + created.message)
    newDocNo = created.data.docNo
    check('造数：新票 ISSUED 且带开票凭证',
      created.data.status === 'ISSUED' && !!created.data.settleVoucherNo,
      `${newDocNo} / ${created.data.settleVoucherNo}`)
  } else {
    check('造数：跳过（真机没有未结应付，只做只读断言）', true, '')
  }

  // ---------------------------------------------- 新建弹窗前端校验
  await page.reload({ waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  await page.getByRole('button', { name: '开票登记' }).click()
  await page.waitForTimeout(800)
  let dialog = page.locator('.el-dialog:visible').last()
  await dialog.getByRole('button', { name: '保存并记账' }).click()
  await page.waitForTimeout(600)
  let warn = flat(await page.locator('.el-message').last().innerText().catch(() => ''))
  check('开票：未选供应商点保存被前端拦住', warn.includes('供应商'), warn)
  await page.screenshot({ path: 'e2e/m80-03-create-dialog.png' })

  await dialog.locator('.el-select').first().click()
  await page.waitForTimeout(500)
  const supplierOptions = await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').allInnerTexts()
  if (supplierOptions.length) {
    await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').first().click()
    await page.waitForTimeout(900)
    const apSelect = dialog.locator('.el-select').nth(2)
    await apSelect.click()
    await page.waitForTimeout(700)
    const apOptions = (await page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
      .allInnerTexts()).map(flat)
    const apHint = flat(await dialog.innerText())
    check('选供应商后「核销应付」能选到未结应付或给出空提示',
      apOptions.some(t => t.includes('未结')) || apHint.includes('没有未结清的应付单'),
      apOptions.slice(0, 3).join(' | ') || '下拉为空')
    await page.keyboard.press('Escape')
    await page.waitForTimeout(400)
  } else {
    check('供应商下拉可展开', false, '没有供应商选项')
  }
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)
  await dialog.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(600)

  // ---------------------------------------------- 新票：处理下拉两项 + 弹窗口径
  if (newDocNo) {
    const rowNew = rowLocator(newDocNo)
    check('新票出现在列表且状态「已开票」', (await rowNew.count()) === 1
      && flat(await rowNew.innerText()).includes('已开票'), newDocNo)
    check('新票行有「处理」按钮', (await rowNew.getByRole('button', { name: '处理' }).count()) === 1, '')

    await rowNew.getByRole('button', { name: '处理' }).click()
    await page.waitForTimeout(600)
    const menu = (await page.locator('.el-dropdown-menu:visible .el-dropdown-menu__item').allInnerTexts()).map(flat)
    check('处理下拉含「到期付款 / 退票」两项',
      menu.length === 2 && menu.some(m => m.includes('到期付款')) && menu.some(m => m.includes('退票')),
      menu.join(' | '))

    // 付款弹窗口径
    await page.locator('.el-dropdown-menu:visible .el-dropdown-menu__item')
      .filter({ hasText: '到期付款' }).first().click()
    await page.waitForTimeout(800)
    dialog = page.locator('.el-dialog:visible').last()
    const payText = flat(await dialog.innerText())
    check('付款弹窗写明「借 2201 / 贷 1002」且不经核销',
      payText.includes('2201') && payText.includes('1002') && payText.includes('不经核销'),
      payText.slice(0, 220))
    await page.screenshot({ path: 'e2e/m80-04-pay-dialog.png' })
    await dialog.getByRole('button', { name: '取消' }).click()
    await page.waitForTimeout(600)

    // 退票弹窗：原因空被拦
    await rowLocator(newDocNo).getByRole('button', { name: '处理' }).click()
    await page.waitForTimeout(600)
    await page.locator('.el-dropdown-menu:visible .el-dropdown-menu__item')
      .filter({ hasText: '退票' }).first().click()
    await page.waitForTimeout(800)
    dialog = page.locator('.el-dialog:visible').last()
    const dishonorText = flat(await dialog.innerText())
    check('退票弹窗写明「借 2201 / 贷 2202 + 新开应付 + 不回滚」',
      dishonorText.includes('2201') && dishonorText.includes('2202')
      && dishonorText.includes('新开') && dishonorText.includes('不回滚'), dishonorText.slice(0, 240))
    await dialog.getByRole('button', { name: '确定' }).click()
    await page.waitForTimeout(700)
    warn = flat(await page.locator('.el-message').last().innerText().catch(() => ''))
    check('退票原因空着点确定被前端拦住', warn.includes('退票原因必填'), warn)
    check('被拦后弹窗仍打开', await dialog.isVisible(), '')
    await page.screenshot({ path: 'e2e/m80-05-dishonor-dialog.png' })
    await dialog.getByRole('button', { name: '取消' }).click()
    await page.waitForTimeout(600)
  }

  // ---------------------------------------------- 页面连带：报表页能读到应付票据
  await page.goto(BASE + '/finance/balance-sheet', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const bsText = flat(await page.locator('body').innerText())
  check('资产负债表页面显示「应付票据」行（值随造数变化）',
    bsText.includes('应付票据'), '')
  await page.screenshot({ path: 'e2e/m80-06-balance-sheet.png', fullPage: true })

  await page.goto(BASE + '/finance/cash-flow', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const cfText = flat(await page.locator('body').innerText())
  check('现金流量表页面显示「购买商品、接受劳务支付的现金」',
    cfText.includes('购买商品、接受劳务支付的现金'), '')
  await page.screenshot({ path: 'e2e/m80-07-cash-flow.png', fullPage: true })

  // ---------------------------------------------- 全程无前端错误
  check('全程无 pageerror / 接口 code≠0', errors.length === 0, errors.slice(0, 4).join(' | '))
} catch (e) {
  fail++
  console.error('[EXCEPTION]', e.message)
} finally {
  await browser.close()
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  if (errors.length) console.log('屏内错误：\n' + errors.slice(0, 10).join('\n'))
  process.exit(fail === 0 ? 0 : 1)
}
