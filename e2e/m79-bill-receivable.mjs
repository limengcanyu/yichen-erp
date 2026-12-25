import { chromium } from 'playwright-core'

// M79 回归：应收票据（收票登记 + 托收 / 贴现 / 背书 / 拒付）—— yichen-erp/docs/bill-receivable-design.md
//
// 真机基线（2026-12-25 真机验收已完成，脚本只读不改）：
//   BR20261225-001 端到端客户   1000 BANK   RECEIVED→COLLECTED  PZ20261225-017 收票 / PZ20261225-021 托收
//   BR20261225-002 端到端客户     88 COMM   RECEIVED→DISHONORED PZ20261225-018 收票 / PZ20261225-022 拒付（新应收 YS20261225-001）
//   BR20261225-003 华东贸易     200 BANK   RECEIVED→ENDORSED    PZ20261225-019 收票 / PZ20261225-023 背书（抵付 YF20261224-002）
//   BR20261225-004 华东贸易     300 BANK   RECEIVED→DISCOUNTED  PZ20261225-020 收票 / PZ20261225-024 贴现（20 天 / 3.6% / 息 0.6 / 实收 299.4）
//   1121 应收票据余额 0（收 1600 − 出 1600），现金流「销售商品收到」含托收 1000 + 贴现实收 299.4。
//
// 造数自己来：新建票要从「未结应收」里挑一张核销，脚本用 receivable-options 现取，
// 因此可重复执行（每次只核销一部分未结），拿不到未结应收时只做只读断言并给出提示。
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
const money = n => Number(n || 0).toFixed(2)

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
  // 侧栏二级菜单默认折叠：先展开「财务管理」再断言入口（坑 49：侧栏真值在 Index.vue 手写数组里）
  const financeGroup = page.locator('.side-menu').getByText('财务管理', { exact: true }).first()
  if (await financeGroup.count()) { await financeGroup.click(); await page.waitForTimeout(600) }
  const sidebar = flat(await page.locator('.side-menu').innerText())
  check('侧栏有「应收票据」入口', sidebar.includes('应收票据'), sidebar.slice(0, 260))
  await page.screenshot({ path: 'e2e/m79-00-sidebar.png' })

  await page.goto(BASE + '/finance/bill-receivables', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('跳转到应收票据页', page.url().includes('/finance/bill-receivables'), page.url())

  const hint = flat(await page.locator('.hint').first().innerText())
  check('页面写明「收票即记账并核销应收 + 四种动作都是终态」',
    hint.includes('1121') && hint.includes('1122') && hint.includes('终态'), hint.slice(0, 200))

  // ---------------------------------------------- 表头
  const headers = (await page.locator('.el-table').nth(0)
    .locator('.el-table__header-wrapper th').allInnerTexts()).map(flat).filter(Boolean)
  const wanted = ['票据单号', '票号', '客户', '类型', '到期日', '票面金额', '状态', '凭证', '操作']
  check('列表 9 列表头齐全', wanted.every(h => headers.includes(h)), headers.join('/'))

  // ---------------------------------------------- 四张终态票
  const rows = await listRows()
  const r1 = rowOf(rows, 'BR20261225-001')
  const r2 = rowOf(rows, 'BR20261225-002')
  const r3 = rowOf(rows, 'BR20261225-003')
  const r4 = rowOf(rows, 'BR20261225-004')

  check('BR-001 已托收 + 托收凭证 PZ20261225-021',
    r1.includes('已托收') && r1.includes('PZ20261225-021'), r1.slice(0, 200))
  check('BR-002 已拒付 + 拒付凭证 PZ20261225-022',
    r2.includes('已拒付') && r2.includes('PZ20261225-022'), r2.slice(0, 200))
  check('BR-003 已背书 + 背书凭证 PZ20261225-023',
    r3.includes('已背书') && r3.includes('PZ20261225-023'), r3.slice(0, 200))
  check('BR-004 已贴现 + 贴现凭证 PZ20261225-024',
    r4.includes('已贴现') && r4.includes('PZ20261225-024'), r4.slice(0, 200))
  check('商业承兑类型显示中文「商业承兑」', r2.includes('商业承兑'), r2.slice(0, 120))

  const r1Buttons = await rowLocator('BR20261225-001').getByRole('button').allInnerTexts()
  check('终态行只剩「详情」（没有「处理」下拉）',
    r1Buttons.length === 1 && flat(r1Buttons[0]) === '详情', r1Buttons.join(' / '))

  await page.screenshot({ path: 'e2e/m79-01-list.png', fullPage: true })

  // ---------------------------------------------- 状态筛选 5 项
  await page.locator('.toolbar .el-select').first().click()
  await page.waitForTimeout(500)
  const statusOptions = (await page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
    .allInnerTexts()).map(flat)
  check('状态下拉含 5 个状态',
    ['在库', '已托收', '已贴现', '已背书', '已拒付'].every(t => statusOptions.some(o => o.includes(t))),
    statusOptions.join(' | ').slice(0, 160))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(400)

  // ---------------------------------------------- 详情：贴现四要素
  await rowLocator('BR20261225-004').getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1200)
  let drawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('贴现详情有处理记录区块', drawer.includes('处理记录'), drawer.slice(-260))
  check('贴现详情：贴现率 3.6 / 剩余 20 天 / 贴现息 0.6 / 实收 299.4',
    drawer.includes('3.6') && drawer.includes('20天') && drawer.includes('0.6') && drawer.includes('299.4'),
    drawer.slice(-260))
  await page.screenshot({ path: 'e2e/m79-02-discount-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 详情：拒付连带
  await rowLocator('BR20261225-002').getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1200)
  drawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('拒付详情：原因 + 新开应收 YS20261225-001',
    drawer.includes('余额不足') && drawer.includes('YS20261225-001'), drawer.slice(-260))
  check('拒付详情提示「不回滚原核销」', drawer.includes('不回滚'), '')
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 详情：背书连带
  await rowLocator('BR20261225-003').getByRole('button', { name: '详情' }).click()
  await page.waitForTimeout(1200)
  drawer = flat(await page.locator('.el-drawer:visible').last().innerText())
  check('背书详情：抵付应付 YF20261224-002', drawer.includes('YF20261224-002'), drawer.slice(-200))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 造数：登记一张新票
  const token = await apiLogin('admin', 'admin123')
  const options = await (await page.request.get(
    `${API}/api/v1/finance/bill-receivables/receivable-options`,
    { headers: { Authorization: 'Bearer ' + token } })).json()
  const candidates = (options.data || []).filter(ar =>
    Number(ar.amount || 0) - Number(ar.settledAmount || 0) >= 50)
  const today = todayStr()

  if (candidates.length > 0) {
    const ar = candidates[0]
    const due = new Date(Date.now() + 45 * 86400000).toISOString().slice(0, 10)
    const created = await (await page.request.post(API + '/api/v1/finance/bill-receivables', {
      headers: { Authorization: 'Bearer ' + token },
      data: {
        customerId: ar.customerId,
        customerName: 'M79回归客户',
        billType: 'BANK_ACCEPT',
        billNo: 'M79-E2E-' + Date.now(),
        drawer: 'M79 回归出票人',
        acceptor: '回归测试银行',
        issueDate: today,
        dueDate: due,
        amount: 50,
        receivedDate: today,
        receivableId: ar.id,
        remark: 'M79 浏览器回归造数'
      }
    })).json()
    if (created.code !== 0) throw new Error('造数失败：' + created.message)
    newDocNo = created.data.docNo
    check('造数：新票 RECEIVED 且带收票凭证', created.data.status === 'RECEIVED' && !!created.data.settleVoucherNo,
      `${newDocNo} / ${created.data.settleVoucherNo}`)
  } else {
    check('造数：跳过（真机没有未结应收，只做只读断言）', true, '')
  }

  // ---------------------------------------------- 新建弹窗前端校验
  await page.reload({ waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  await page.getByRole('button', { name: '收票登记' }).click()
  await page.waitForTimeout(800)
  let dialog = page.locator('.el-dialog:visible').last()
  await dialog.getByRole('button', { name: '保存并记账' }).click()
  await page.waitForTimeout(600)
  let warn = flat(await page.locator('.el-message').last().innerText().catch(() => ''))
  check('新建票：未选客户点保存被前端拦住', warn.includes('客户'), warn)
  await page.screenshot({ path: 'e2e/m79-03-create-dialog.png' })

  // 选客户后应收下拉应有值
  await dialog.locator('.el-select').first().click()
  await page.waitForTimeout(500)
  const customerOptions = await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').allInnerTexts()
  if (customerOptions.length) {
    await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').first().click()
    await page.waitForTimeout(900)
    // 打开「核销应收」下拉：有未结应收就要能选；没有就要给出「没有未结清」的明确提示
    const arSelect = dialog.locator('.el-select').nth(2)
    await arSelect.click()
    await page.waitForTimeout(700)
    const arOptions = (await page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
      .allInnerTexts()).map(flat)
    const arHint = flat(await dialog.innerText())
    check('选客户后「核销应收」能选到未结应收或给出空提示',
      arOptions.some(t => t.includes('未结')) || arHint.includes('没有未结清的应收单'),
      arOptions.slice(0, 3).join(' | ') || '下拉为空')
    await page.keyboard.press('Escape')
    await page.waitForTimeout(400)
  } else {
    check('客户下拉可展开', false, '没有客户选项')
  }
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)
  await dialog.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(600)

  // ---------------------------------------------- 新票：处理下拉四项 + 各弹窗口径
  if (newDocNo) {
    const rowNew = rowLocator(newDocNo)
    check('新票出现在列表且未结状态「在库」', (await rowNew.count()) === 1
      && flat(await rowNew.innerText()).includes('在库'), newDocNo)
    check('新票行有「处理」按钮', (await rowNew.getByRole('button', { name: '处理' }).count()) === 1, '')

    await rowNew.getByRole('button', { name: '处理' }).click()
    await page.waitForTimeout(600)
    const menu = (await page.locator('.el-dropdown-menu:visible .el-dropdown-menu__item').allInnerTexts()).map(flat)
    check('处理下拉含托收 / 贴现 / 背书抵付 / 拒付四项',
      ['托收', '贴现', '背书抵付', '拒付'].every(t => menu.some(m => m.includes(t))), menu.join(' | '))

    // 托收弹窗口径
    await page.locator('.el-dropdown-menu:visible .el-dropdown-menu__item').filter({ hasText: '托收' }).first().click()
    await page.waitForTimeout(800)
    dialog = page.locator('.el-dialog:visible').last()
    const collectText = flat(await dialog.innerText())
    check('托收弹窗写明「借 1002 / 贷 1121」', collectText.includes('1002') && collectText.includes('1121'), collectText.slice(0, 200))
    await page.screenshot({ path: 'e2e/m79-04-collect-dialog.png' })
    await dialog.getByRole('button', { name: '取消' }).click()
    await page.waitForTimeout(600)

    // 贴现弹窗：预览息与后端算式一致
    await rowLocator(newDocNo).getByRole('button', { name: '处理' }).click()
    await page.waitForTimeout(600)
    await page.locator('.el-dropdown-menu:visible .el-dropdown-menu__item').filter({ hasText: '贴现' }).first().click()
    await page.waitForTimeout(800)
    dialog = page.locator('.el-dialog:visible').last()
    const discountText = flat(await dialog.innerText())
    const daysMatch = discountText.match(/剩余天数(\d+)天/)
    const days = daysMatch ? Number(daysMatch[1]) : 0
    const interestMatch = discountText.match(/贴现息¥([\d.]+)/)
    const netMatch = discountText.match(/实收金额¥([\d.]+)/)
    const shownInterest = interestMatch ? Number(interestMatch[1]) : -1
    const shownNet = netMatch ? Number(netMatch[1]) : -1
    const expectInterest = 50 * 3.6 / 100 * days / 360
    const expectNet = 50 - expectInterest
    // 页面只显示 2 位小数（money()），按 1 分容差比，不用字符串等值（49.775 的 toFixed 会与期望差 1 分）
    check('贴现弹窗预览：剩余天数 / 贴现息 / 实收与算式一致',
      days > 0 && Math.abs(shownInterest - expectInterest) <= 0.01 && Math.abs(shownNet - expectNet) <= 0.01,
      `days=${days} 页面息=${shownInterest} 期望=${expectInterest.toFixed(4)} 页面实收=${shownNet} 期望=${expectNet.toFixed(4)}`)
    await page.screenshot({ path: 'e2e/m79-05-discount-dialog.png' })
    await dialog.getByRole('button', { name: '取消' }).click()
    await page.waitForTimeout(600)

    // 拒付弹窗：原因空被拦
    await rowLocator(newDocNo).getByRole('button', { name: '处理' }).click()
    await page.waitForTimeout(600)
    await page.locator('.el-dropdown-menu:visible .el-dropdown-menu__item').filter({ hasText: '拒付' }).first().click()
    await page.waitForTimeout(800)
    dialog = page.locator('.el-dialog:visible').last()
    await dialog.getByRole('button', { name: '确定' }).click()
    await page.waitForTimeout(700)
    warn = flat(await page.locator('.el-message').last().innerText().catch(() => ''))
    check('拒付原因空着点确定被前端拦住', warn.includes('拒付原因必填'), warn)
    check('被拦后弹窗仍打开', await dialog.isVisible(), '')
    await dialog.getByRole('button', { name: '取消' }).click()
    await page.waitForTimeout(600)
  }

  // ---------------------------------------------- 现金流量表连带
  await page.goto(BASE + '/finance/cash-flow', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const cashFlowApi = await (await page.request.get(
    `${API}/api/v1/finance/reports/cash-flow?from=${today.slice(0, 7)}-01&to=${today}`,
    { headers: { Authorization: 'Bearer ' + token } })).json()
  const rowsCf = cashFlowApi.data?.sections?.flatMap(s => s.rows) || []
  const salesCash = rowsCf.find(r => r.item === '销售商品、提供劳务收到的现金')
  check('现金流「销售商品收到」≥ 1299.40（含托收 1000 + 贴现实收 299.4）',
    salesCash && Number(salesCash.amount) >= 1299.4, salesCash ? String(salesCash.amount) : '无此行')
  check('现金流无未映射科目', !cashFlowApi.data?.unmapped || cashFlowApi.data.unmapped.length === 0,
    JSON.stringify(cashFlowApi.data?.unmapped || []))
  check('间接法与直接法 diff = 0（1121 已进 AR_CODES）',
    cashFlowApi.data?.indirect && Number(cashFlowApi.data.indirect.diff) === 0,
    String(cashFlowApi.data?.indirect?.diff))
  const pageText = flat(await page.locator('body').innerText())
  check('现金流量表页面显示「销售商品、提供劳务收到的现金」',
    pageText.includes('销售商品、提供劳务收到的现金'), '')
  await page.screenshot({ path: 'e2e/m79-06-cash-flow.png', fullPage: true })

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
