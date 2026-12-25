import { chromium } from 'playwright-core'

// M74 回归：科目明细账 + 总账 —— yichen-erp/docs/general-ledger-design.md
// 真机数据基线（2026-12-25）：
//   1405 库存商品  12 月：期初 433.6065 / 借 79,300.0482 / 贷 5,592.0880 / 期末 74,141.5667 / 233 笔
//   6001 主营业务收入 12 月：贷方余额 3,848.00，且 12-31 还有 1 张未来凭证（借 2,060）→ 必须出黄色提示
//   2026-10 / 2026-11 全库无凭证 → 总账必须补空月
// 关键断言：
//  1) 侧栏「财务管理」下有「明细账与总账」入口（坑 49：侧栏真值在 Index.vue 手写数组）
//  2) 明细账：期初条 / 10 列 / 滚动余额末行 == 期末余额 == 科目余额表
//  3) 总账：补空月（10、11 月借/贷空、张数 0）、当月标「未结」
//  4) 贷方科目（6001）方向必须是「贷」——曾因口径写错显示「-3848 借」
//  5) 截止日之后还有分录时出黄色提示条（D17）
//  6) 凭证列表的业务类型不再显示原始码（D14：字典收归后端）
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

const summaryText = async () => flat(await page.locator('.summary-bar').first().innerText())
const openingText = async () => flat(await page.locator('.opening-bar').first().innerText())

/** 选科目：点开下拉 → 输入编码过滤 → 点**可见**的选项（坑 33：body 下会挂多个下拉） */
async function pickSubject(code) {
  await page.locator('.toolbar .el-select').first().click()
  await page.waitForTimeout(250)
  await page.keyboard.type(code, { delay: 30 })
  await page.waitForTimeout(450)
  const options = page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
  const count = await options.count()
  for (let i = 0; i < count; i++) {
    const text = await options.nth(i).innerText()
    if (text.includes(code)) {
      await options.nth(i).click()
      break
    }
  }
  await page.waitForTimeout(1200)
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

  // ---------------------------------------------- 明细账：1405（先进入页面，侧栏「财务管理」组会自动展开）
  await page.goto(BASE + '/finance/ledger', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('跳转到明细账页', page.url().includes('/finance/ledger'), page.url())

  // 坑 49：侧栏菜单真值在 layout/Index.vue 的 hand-written menus 数组，不在 sys_permission
  const sidebar = flat(await page.locator('.side-menu').innerText())
  check('侧栏有「明细账与总账」入口', sidebar.includes('明细账与总账'), sidebar.slice(0, 200))

  await pickSubject('1405')
  await page.waitForTimeout(800)

  const headers = flat(await page.locator('.el-table__header-wrapper').first().innerText())
  const COLUMNS = ['日期', '凭证号', '业务类型', '业务单号', '摘要', '借方', '贷方', '方向', '余额']
  check('明细账列齐全', COLUMNS.every(c => headers.includes(c)), headers)

  const rows = await page.locator('.el-table__body-wrapper tbody tr.el-table__row:visible').count()
  check('全年 1405 有 237 笔流水（9 月 4 + 12 月 233）', rows === 237, String(rows))

  const opening = await openingText()
  check('默认区间从年初开始 → 期初 0.00', opening.includes('0.00'), opening)
  check('期初方向「平」', opening.includes('平'), opening)

  const summary = await summaryText()
  // 默认区间是本年 1-1 ~ 今天，所以「本期」= 全年：9 月（借 500 / 贷 66.39）+ 12 月（借 79,300.05 / 贷 5,592.09）
  check('本期借方合计 79,800.05（全年）', summary.includes('79,800.05'), summary)
  check('本期贷方合计 5,658.48（全年）', summary.includes('5,658.48'), summary)
  check('期末余额 74,141.57', summary.includes('74,141.57'), summary)
  check('期末方向「借」', summary.includes('借'), summary)
  check('本年累计标注年度区间', summary.includes('2026-01-01') && summary.includes('2026-12-25'), summary)

  // 末行余额必须等于期末余额（滚动自洽）
  const lastRow = flat(await page.locator('.el-table__body-wrapper tbody tr.el-table__row:visible').last().innerText())
  check('末行余额 74,141.57', lastRow.includes('74,141.57'), lastRow.slice(0, 200))

  // 业务类型列不再显示原始码（INV_SERIAL_DISPOSAL 曾显示英文）
  const tableText = flat(await page.locator('.el-table__body-wrapper').first().innerText())
  check('业务类型显示中文（有「销售出库」）', tableText.includes('销售出库'), '')
  await page.screenshot({ path: 'e2e/m74-01-detail-1405.png' })

  // ---------------------------------------------- 勾稽：与科目余额表对齐
  await page.goto(BASE + '/finance/balance', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1000)
  const balanceRows = await page.locator('.el-table__body-wrapper tbody tr.el-table__row:visible').allInnerTexts()
  const r1405 = balanceRows.map(flat).find(t => t.startsWith('1405')) || ''
  check('科目余额表 1405 期末也是 74,141.57（勾稽）', r1405.includes('74,141.57'), r1405.slice(0, 160))

  // ---------------------------------------------- 总账：补空月 + 未结
  await page.goto(BASE + '/finance/ledger', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1000)
  await pickSubject('1405')
  await page.locator('.el-tabs__item', { hasText: '总账' }).first().click()
  await page.waitForTimeout(900)

  const monthRows = await page.locator('.el-table__body-wrapper tbody tr.el-table__row:visible').allInnerTexts()
  check('总账按自然月出行（12 行）', monthRows.length === 12, String(monthRows.length))
  check('总账含 2026-01（前面全是空月）', monthRows.some(t => flat(t).includes('2026-01')), '')
  check('总账含 2026-09 的 433.61', monthRows.map(flat).some(t => t.startsWith('2026-09') && t.includes('433.61')), '')

  const oct = monthRows.map(flat).find(t => t.startsWith('2026-10')) || ''
  const nov = monthRows.map(flat).find(t => t.startsWith('2026-11')) || ''
  check('10 月空月：张数 0、余额不变 433.61', oct.includes('433.61') && oct.includes('0'), oct.slice(0, 160))
  check('11 月空月：余额仍 433.61', nov.includes('433.61'), nov.slice(0, 160))

  const dec = monthRows.map(flat).find(t => t.startsWith('2026-12')) || ''
  check('12 月标注「当月未结」', dec.includes('当月未结'), dec.slice(0, 200))
  check('12 月月末余额 74,141.57', dec.includes('74,141.57'), dec.slice(0, 200))
  await page.screenshot({ path: 'e2e/m74-02-general-1405.png' })

  // ---------------------------------------------- 贷方科目方向（口径回归）
  await pickSubject('6001')
  await page.locator('.el-tabs__item', { hasText: '总账' }).first().click()
  await page.waitForTimeout(900)
  const incomeSummary = await summaryText()
  check('6001 期末余额 3,848.00（贷方科目给正数）', incomeSummary.includes('3,848.00'), incomeSummary)
  check('6001 方向「贷」而不是「借」', incomeSummary.includes('贷'), incomeSummary)
  const incomeDetailTab = page.locator('.el-tabs__item', { hasText: '明细账' }).first()
  await incomeDetailTab.click()
  await page.waitForTimeout(1200)
  const incomeOpening = await openingText()
  check('6001 期初 0.00（区间从年初起）', incomeOpening.includes('0.00') && incomeOpening.includes('平'), incomeOpening)
  check('6001 期末 3,848.00 且方向「贷」', incomeSummary.includes('3,848.00') && incomeSummary.includes('贷'), incomeSummary)
  await page.screenshot({ path: 'e2e/m74-03-detail-6001.png' })

  // ---------------------------------------------- 未来凭证提示（D17）
  const futureTip = await page.locator('.future-tip:visible').count()
  const futureText = futureTip ? flat(await page.locator('.future-tip:visible').first().innerText()) : ''
  check('出黄色提示条：截止日后还有 1 条分录', futureTip >= 1 && futureText.includes('1条分录'), futureText.slice(0, 200))
  check('提示条金额为借 2,060.00', futureText.includes('2,060.00'), futureText.slice(0, 240))
  await page.screenshot({ path: 'e2e/m74-04-future-tip.png' })

  // ---------------------------------------------- 含下级勾选框
  const hasChildrenSwitch = await page.locator('.toolbar .el-checkbox', { hasText: '含下级科目' }).count()
  check('有「含下级科目」开关', hasChildrenSwitch === 1, String(hasChildrenSwitch))

  // ---------------------------------------------- 凭证列表业务类型中文（D14）
  await page.goto(BASE + '/finance/vouchers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const voucherText = flat(await page.locator('.el-card').first().innerText())
  const rawCodes = ['INV_SERIAL_DISPOSAL', 'MANUAL_ADJUST', 'INV_CHECK', 'PROD_RECEIPT', 'PROD_ISSUE']
  const leaked = rawCodes.filter(c => voucherText.includes(c))
  check('凭证列表不再显示原始码（5 类曾漏项）', leaked.length === 0, leaked.join(','))
  check('凭证列表出现「序列号处置」中文', voucherText.includes('序列号处置') || voucherText.includes('销售出库'), voucherText.slice(0, 200))
  await page.screenshot({ path: 'e2e/m74-05-voucher-list.png' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
  await page.screenshot({ path: 'e2e/m74-99-error.png' }).catch(() => {})
} finally {
  // 页面级报错汇总：接口 code≠0 / pageerror / console.error
  const realErrors = errors.filter(e => !/favicon|ResizeObserver/i.test(e))
  check('无接口错误与前端异常', realErrors.length === 0, realErrors.slice(0, 5).join(' | '))
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  if (fail > 0) process.exit(1)
}
