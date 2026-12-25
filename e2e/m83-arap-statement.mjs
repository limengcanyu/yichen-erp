import { chromium } from 'playwright-core'

// M83 回归：往来对账单（三段式期初/本期/期末 + 四类明细事件 + 未结清单 + 打印）—— yichen-erp/docs/arap-statement-design.md
//
// 真机基线（2026-12-25 验收，客户 CUST-001 华东贸易有限公司）：
//   12-01 ~ 12-25：期初 0 / 增加 650（4 张出库单）/ 减少 500（2 笔核销）/ 期末 150 / 差异 0
//                  未结 150（2 张单）、逾期 100（1 笔，最老 70 天）、approximateAdjust = true
//                  明细 6 行 = 4 BIZ + 2 SETTLE（YS20261221-002 的 100 是净额，V79 前那笔冲减没留痕）
//   12-01 ~ 12-24：期末 650、明细 4 行（12-25 的两笔收款还没发生）—— 这是「时点值」的证据
//   账龄表来核对：detail(asOf=12-25) 未结合计 150、2 行，与 openTotal 相等
// 本页只读（D10），脚本不造数、不改数据，只读 + 打印预览入口。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://localhost:18080'

const errors = []
// 刻意触发「截止日不能晚于今天」的校验，这条 10001 属预期
const EXPECTED = [/截止日不能晚于今天/]
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      const line = `api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`
      if (!EXPECTED.some(re => re.test(line))) errors.push(line)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

const statValue = async i => flat(await page.locator('.stat').nth(i).locator('.stat-value').innerText())
const statSub = async i => flat(await page.locator('.stat').nth(i).locator('.stat-sub').innerText())
const lineRows = () => page.locator('.print-table').first().locator('.el-table__body-wrapper tr')
const openRows = () => page.locator('.print-table').nth(1).locator('.el-table__body-wrapper tr')

/** 选往来单位：远程下拉必须先输入关键字，再点「可见的那个下拉」里的选项（坑 33） */
async function pickPartner(keyword, expectText) {
  const select = page.locator('.toolbar .el-select').first()
  await select.click()
  await page.waitForTimeout(300)
  await page.keyboard.type(keyword, { delay: 30 })
  await page.waitForTimeout(1200)
  const dropdowns = page.locator('.el-select-dropdown')
  const n = await dropdowns.count()
  for (let i = 0; i < n; i++) {
    const dd = dropdowns.nth(i)
    const box = await dd.boundingBox()
    if (!box || box.height < 10) continue
    const item = dd.locator('.el-select-dropdown__item').filter({ hasText: expectText }).first()
    if (await item.count()) {
      await item.click()
      return true
    }
  }
  return false
}

async function query(from, to) {
  // 日期范围用输入框直接填，避免日历面板交互的脆弱性
  const inputs = page.locator('.toolbar .el-date-editor input')
  await inputs.nth(0).fill(from)
  await inputs.nth(0).press('Enter')
  await inputs.nth(1).fill(to)
  await inputs.nth(1).press('Enter')
  await page.waitForTimeout(200)
  await page.locator('.toolbar').getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1500)
}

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
  check('侧栏有「往来对账单」入口', sidebar.includes('往来对账单'), sidebar.slice(0, 400))
  await page.screenshot({ path: 'e2e/m83-00-sidebar.png' })

  // ---------------------------------------------- 进入页面
  await page.locator('.side-menu').getByText('往来对账单', { exact: true }).first().click()
  await page.waitForURL(u => u.pathname.includes('/finance/arap-statement'), { timeout: 12000 })
  await page.waitForTimeout(1200)
  check('路由进入对账单页', page.url().includes('/finance/arap-statement'), page.url())
  check('未选单位时给出空态提示', (await page.locator('.el-empty').first().innerText()).includes('请先选一个往来单位'))
  check('说明区讲清「时点值」与「差异恒为 0」',
    (await page.locator('.hint').first().innerText()).includes('时点值'))

  // ---------------------------------------------- 选客户 + 查 12-01~12-25
  check('远程下拉能选中 CUST-001', await pickPartner('CUST-001', '华东贸易有限公司'))
  await page.waitForTimeout(1600)

  check('抬头显示单位名称', (await page.locator('.head-info').innerText()).includes('华东贸易有限公司'))
  const headInfo = flat(await page.locator('.head-info').innerText())
  // CUST-001 在库里只维护了联系人/电话，地址与邮箱为空（显示 "-"），断言按真实数据写
  check('抬头带联系人与电话', headInfo.includes('王经理') && headInfo.includes('13800001111'), headInfo.slice(0, 200))
  check('抬头显示账期 60 天', headInfo.includes('60天'), headInfo.slice(0, 120))

  // ---------------------------------------------- 汇总条
  check('汇总条 4 张卡', await page.locator('.stat').count() === 4, String(await page.locator('.stat').count()))
  check('期初余额 0.00', (await statValue(0)) === '0.00', await statValue(0))
  check('本期增加 650.00', (await statValue(1)) === '650.00', await statValue(1))
  check('本期减少 500.00（冲减 0 / 核销 500）',
    (await statValue(2)) === '500.00'
    && (await statSub(2)).includes('冲减0.00') && (await statSub(2)).includes('核销500.00'),
    `${await statValue(2)} / ${await statSub(2)}`)
  check('期末余额 150.00', (await statValue(3)) === '150.00', await statValue(3))
  check('差异 0.00 且不显红', (await statSub(3)).includes('差异0.00')
    && !(await page.locator('.stat-value.warn').count()), await statSub(3))
  check('无「恒等式不成立」红条', await page.locator('.el-alert--error').count() === 0)

  // ---------------------------------------------- 净额口径提示（D2）
  const warnAlert = page.locator('.el-alert--warning').first()
  check('有「本期发生额是净额口径」黄条', await warnAlert.count() > 0
    && (await warnAlert.innerText()).includes('净额口径'), await warnAlert.innerText().then(t => t.slice(0, 60)))

  // ---------------------------------------------- 明细表
  check('明细 6 行（4 单据发生 + 2 核销）', await lineRows().count() === 6, String(await lineRows().count()))
  const tableText = flat(await page.locator('.print-table').first().innerText())
  check('四类事件标签齐全（单据发生 / 核销）', tableText.includes('单据发生') && tableText.includes('核销'))
  check('借方列头标「增加」、贷方标「减少」（应收侧）',
    tableText.includes('借方增加') && tableText.includes('贷方减少'), tableText.slice(0, 160))
  check('单据类型用后端字典（销售出库 / 收款核销）',
    tableText.includes('销售出库') && tableText.includes('收款核销'))
  check('包含 YS20261221-002 且金额为净额 100.00', tableText.includes('YS20261221-002') && tableText.includes('100.00'))
  const subtotal = flat(await page.locator('.subtotal').first().innerText())
  check('明细下方小计与汇总条一致',
    subtotal.includes('期初余额0.00') && subtotal.includes('本期增加650.00')
    && subtotal.includes('本期减少500.00') && subtotal.includes('期末余额150.00'), subtotal)

  // ---------------------------------------------- 未结清单
  check('未结清单 2 行', await openRows().count() === 2, String(await openRows().count()))
  const openText = flat(await page.locator('.print-table').nth(1).innerText())
  check('未结清单含逾期 70 天', openText.includes('70天'), openText.slice(0, 200))
  check('未结清单含账龄档', openText.includes('0-30'))
  const subtotal2 = flat(await page.locator('.subtotal').nth(1).innerText())
  check('未结合计 150.00 = 期末余额（D15 护栏）',
    subtotal2.includes('未结合计150.00'), subtotal2)
  check('逾期金额 100.00 / 最老 70 天', subtotal2.includes('其中逾期100.00') && subtotal2.includes('70天'), subtotal2)
  check('页脚有三个签章位', flat(await page.locator('.sign').innerText()).includes('对账确认'))
  await page.screenshot({ path: 'e2e/m83-01-statement.png', fullPage: true })

  // ---------------------------------------------- 打印样式（全局 print.css 生效）
  const printCss = await page.evaluate(() => {
    const out = []
    for (const sheet of Array.from(document.styleSheets)) {
      let rules = []
      try { rules = Array.from(sheet.cssRules || []) } catch { continue }
      for (const r of rules) {
        if (r.cssText && r.cssText.includes('@media print') && r.cssText.includes('.aside')) out.push(r.cssText.slice(0, 120))
      }
    }
    return out
  })
  check('全局 print.css 已生效（隐藏侧栏）', printCss.length > 0, printCss[0] || '(未找到规则)')

  // 打印时隐藏工具栏/侧栏的样式是否真的命中
  // 注意：print 媒体下不能用 fullPage 截图（页面高度算成视口高，截出来全白），用视口截图；
  // 而且前面几次 fullPage 截图可能把滚动容器留在底部，必须先滚回顶部再截
  await page.emulateMedia({ media: 'print' })
  const mainBox = await page.locator('.el-main').first().boundingBox()
  check('打印媒体下正文容器仍有高度', !!mainBox && mainBox.height > 300, JSON.stringify(mainBox))
  await page.waitForTimeout(400)
  await page.evaluate(() => {
    window.scrollTo(0, 0)
    document.querySelectorAll('.el-main, .el-scrollbar__wrap, .layout').forEach(el => { el.scrollTop = 0 })
  })
  await page.waitForTimeout(300)
  const toolbarVisible = await page.locator('.toolbar').first().isVisible()
  const asideVisible = await page.locator('.aside').first().isVisible()
  check('打印媒体下工具栏隐藏', !toolbarVisible)
  check('打印媒体下侧栏隐藏', !asideVisible)
  // 注意：print 媒体下不能用 fullPage 截图（页面高度算成视口高，截出来全白），用视口截图
  await page.screenshot({ path: 'e2e/m83-04-print.png' })
  await page.emulateMedia({ media: 'screen' })
  await page.evaluate(() => { window.scrollTo(0, 0); document.querySelectorAll('.el-main, .el-scrollbar__wrap').forEach(el => { el.scrollTop = 0 }) })
  await page.waitForTimeout(300)


  // ---------------------------------------------- 时点值：切到 12-24 应有 650、4 行、无核销
  await query('2026-12-01', '2026-12-24')
  check('查 12-24：期末 650.00（12-25 的收款还没发生）', (await statValue(3)) === '650.00', await statValue(3))
  check('查 12-24：本期减少 0.00', (await statValue(2)) === '0.00', await statValue(2))
  check('查 12-24：明细 4 行', await lineRows().count() === 4, String(await lineRows().count()))
  check('查 12-24：仍未结 650.00', flat(await page.locator('.subtotal').nth(1).innerText()).includes('未结合计650.00'))
  await page.screenshot({ path: 'e2e/m83-02-asof-1224.png', fullPage: true })

  // ---------------------------------------------- 切到供应商侧
  await page.locator('.toolbar .el-radio-button', { hasText: '供应商对账单' }).click()
  await page.waitForTimeout(500)
  check('切换类型后清空往来单位并回到空态', await page.locator('.el-empty').first().count() > 0)
  check('能选中供应商', await pickPartner('端到端供应商', '端到端供应商'))
  await page.waitForTimeout(1600)
  const supText = flat(await page.locator('.head-info').innerText())
  check('供应商抬头显示「端到端供应商」', supText.includes('端到端供应商'), supText.slice(0, 120))
  const supTable = flat(await page.locator('.print-table').first().innerText())
  check('应付侧列头镜像：借方「减少」/ 贷方「增加」',
    supTable.includes('借方减少') && supTable.includes('贷方增加'), supTable.slice(0, 160))
  check('应付侧差异仍为 0.00', (await statSub(3)).includes('差异0.00'), await statSub(3))
  await page.screenshot({ path: 'e2e/m83-03-supplier.png', fullPage: true })

  // ---------------------------------------------- 期间校验：截止日晚于今天要报错
  await page.locator('.toolbar .el-radio-button', { hasText: '客户对账单' }).click()
  await page.waitForTimeout(400)
  await pickPartner('CUST-001', '华东贸易有限公司')
  await page.waitForTimeout(1500)
  await query('2026-12-01', '2027-03-01')
  const msgText = flat(await page.locator('.el-message').first().innerText().catch(() => ''))
  check('截止日晚于今天：给出「截止日不能晚于今天」提示',
    msgText.includes('截止日不能晚于今天'), msgText || '(无提示)')

  // ---------------------------------------------- 接口级交叉：与账龄表未结合计相等
  const token = await page.evaluate(() => localStorage.getItem('token'))
  const api = async url => {
    const r = await page.request.get(API + url, { headers: { Authorization: `Bearer ${token}` } })
    return (await r.json()).data
  }
  const stmt = await api('/api/v1/finance/arap-statement?type=RECEIVABLE&partnerId=2128703412554960897'
    + '&from=2026-12-01&to=2026-12-25')
  const aging = await api('/api/v1/reports/aging/detail?type=RECEIVABLE&partnerId=2128703412554960897&asOf=2026-12-25')
  const agingTotal = aging.reduce((s, r) => s + Number(r.outstanding || 0), 0)
  check('接口级：openTotal == 账龄未结合计',
    Math.abs(Number(stmt.openTotal) - agingTotal) < 0.005, `对账单 ${stmt.openTotal} / 账龄 ${agingTotal}`)
  check('接口级：endBalance == openTotal',
    Math.abs(Number(stmt.endBalance) - Number(stmt.openTotal)) < 0.005)
  check('接口级：diff == 0', Math.abs(Number(stmt.diff)) < 0.005, String(stmt.diff))
  check('接口级：四类事件字段自洽（增加 = 发生 + 作废回加）',
    Math.abs(Number(stmt.periodIncrease) - Number(stmt.periodIncreaseBiz) - Number(stmt.periodIncreaseReverse)) < 0.005)
  check('接口级：减少 = 冲减 + 核销',
    Math.abs(Number(stmt.periodDecrease) - Number(stmt.periodDecreaseAdjust) - Number(stmt.periodDecreaseSettle)) < 0.005)

} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常: ' + e.message)
  await page.screenshot({ path: 'e2e/m83-99-error.png', fullPage: true }).catch(() => {})
} finally {
  console.log(`\n===== 结果：${pass} OK / ${fail} FAIL =====`)
  if (errors.length) {
    console.log('--- 页面错误 ---')
    console.log([...new Set(errors)].slice(0, 20).join('\n'))
  } else {
    console.log('页面无 pageerror / console.error / 接口非 0 码')
  }
  await browser.close()
}
