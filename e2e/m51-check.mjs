import { chromium } from 'playwright-core'

// M51 回归：利润表（损益表）从「4 张卡」升级为「21 行两列表」后的表现。
// 关键断言：固定 21 行、三个小计、本期/本年累计双列、缩进、月末被今天截断（不会默认报错）、
// 未映射提示条在 balanced=true 时不出现、毛利率与行值自证一致。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1180 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
const profitCalls = []
page.on('response', async r => {
  if (r.url().includes('/reports/profit')) profitCalls.push(r.url())
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 70)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const num = (s) => {
  const t = String(s).trim()
  if (!/[\d]/.test(t)) return 0
  return Number(t.replace(/[^\d.-]/g, ''))
}
const rows = () => page.locator('.el-table__body:visible tbody tr')
const cellText = async (i, col) => (await rows().nth(i).locator('td').nth(col).innerText()).replace(/\s+/g, ' ')

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1000)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 打开利润表（默认「本月」，月末必须被今天截断）----
  await page.goto(BASE + '/finance/profit', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)

  check('进页面不报错（截止日不超过今天）', !errors.some(e => e.includes('10001') || e.includes('截止日')),
    errors.slice(0, 2).join(' | '))
  // 以用户可见状态为准：日期框有值、区间文案与请求参数一致（首屏请求本身可能先走一次空参默认本月）
  const dateInputs = await page.locator('.el-date-editor input').evaluateAll(els => els.map(e => e.value))
  check('日期框自动填好本月区间', dateInputs.length === 2 && /^\d{4}-\d{2}-\d{2}$/.test(dateInputs[0]),
    dateInputs.join(' ~ '))
  const hintText = (await page.locator('.hint').innerText()).replace(/\s+/g, ' ')
  check('区间文案与日期框一致', hintText.includes(dateInputs[0]) && hintText.includes(dateInputs[1]), hintText)
  check('请求带 from/to（至少一次）', profitCalls.some(u => /from=\d{4}-\d{2}-\d{2}/.test(u)),
    profitCalls.length + ' 次请求')

  // ---- 表头 ----
  const header = (await page.locator('.el-table__header:visible').first().innerText()).replace(/\s+/g, ' ')
  check('表头含「项目 / 本期金额 / 本年累计」',
    header.includes('项目') && header.includes('本期金额') && header.includes('本年累计'), header)

  // ---- 21 行结构 ----
  const rowCount = await rows().count()
  check('固定 21 行', rowCount === 21, `${rowCount} 行`)

  const names = []
  for (let i = 0; i < rowCount; i++) names.push(await cellText(i, 0))
  const need = ['一、营业收入', '减：营业成本', '管理费用', '二、营业利润', '三、利润总额', '四、净利润']
  check('含六大关键行', need.every(n => names.some(x => x.includes(n))),
    need.filter(n => !names.some(x => x.includes(n))).join(',') || '全部命中')
  const indent = await rows().filter({ hasText: '其中：主营业务收入' }).first()
    .locator('td').first().locator('span').first()
    .evaluate(el => parseFloat(getComputedStyle(el).paddingLeft) || 0)
  check('「其中」明细带缩进（level 生效）', indent > 0, indent + 'px')

  // ---- 小计行有背景类 ----
  const subtotalRows = await page.locator('.el-table__body:visible tbody tr.subtotal-row').count()
  check('三个小计行有高亮背景', subtotalRows === 3, `${subtotalRows} 行`)

  // ---- 指标卡 5 张 ----
  const cards = await page.locator('.metric').count()
  const cardText = (await page.locator('.metrics').innerText()).replace(/\s+/g, ' ')
  check('5 张指标卡', cards === 5, `${cards} 张`)
  check('卡片含毛利率与净利率', /毛利率/.test(cardText) && /净利率/.test(cardText), cardText.slice(0, 150))

  // ---- 指标卡与行值自证一致：营业收入本期 ----
  const revenueCard = num((await page.locator('.metric', { hasText: '营业收入' }).first()
    .locator('.value').innerText()))
  const revenueRow = num(await rows().filter({ hasText: /^一、营业收入/ }).first().locator('td').nth(1).innerText())
  check('卡片营业收入 = 行「一、营业收入」本期', Math.abs(revenueCard - revenueRow) < 0.01,
    `${revenueCard} vs ${revenueRow}`)

  // ---- 毛利 = 收入 − 成本（行值自证）----
  const costRow = num(await rows().filter({ hasText: /减：营业成本/ }).first().locator('td').nth(1).innerText())
  const grossCard = num((await page.locator('.metric', { hasText: '毛利' }).first().locator('.value').innerText()))
  check('毛利 = 营业收入 − 营业成本', Math.abs((revenueRow - costRow) - grossCard) < 0.01,
    `${revenueRow} − ${costRow} = ${(revenueRow - costRow).toFixed(4)} vs 卡片 ${grossCard}`)

  // ---- 净利润行 = 指标卡净利润 ----
  const netRow = num(await rows().filter({ hasText: /四、净利润/ }).first().locator('td').nth(1).innerText())
  const netCard = num((await page.locator('.metric', { hasText: '净利润' }).first()
    .locator('.value').innerText()))
  check('「四、净利润」本期 = 指标卡净利润', Math.abs(netRow - netCard) < 0.01, `${netRow} vs ${netCard}`)

  // ---- 切「本年」：本期列应等于累计列（同一起止）----
  await page.locator('button', { hasText: '本年' }).first().click()
  await page.waitForTimeout(1800)
  check('切「本年」后请求仍成功（截断到今天）', !errors.some(e => e.includes('10001')),
    errors.slice(0, 2).join(' | '))
  const revCur = num(await rows().filter({ hasText: /^一、营业收入/ }).first().locator('td').nth(1).innerText())
  const revYtd = num(await rows().filter({ hasText: /^一、营业收入/ }).first().locator('td').nth(2).innerText())
  check('本年视图：本期列 = 累计列', Math.abs(revCur - revYtd) < 0.01, `${revCur} vs ${revYtd}`)
  check('本年视图请求带年初始', profitCalls.some(u => /from=\d{4}-01-01/.test(u)),
    profitCalls.slice(-2).join(' | '))

  // ---- 未映射提示条：真机 balanced=true 时不出现 ----
  const alertCount = await page.locator('.unmapped').count()
  check('无未映射科目时不显示黄条', alertCount === 0, `${alertCount} 个提示条`)

  // ---- 报表页脚口径说明 ----
  const foot = (await page.locator('.foot').innerText()).replace(/\s+/g, ' ')
  check('页脚写明「已排除期末结转损益凭证」', foot.includes('排除期末结转'), foot.slice(0, 120))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
} finally {
  if (errors.length) {
    console.log('\n--- 页面/接口错误 ---')
    errors.slice(0, 8).forEach(e => console.log('  ' + e))
  }
  await page.screenshot({ path: 'e2e/m51-profit.png', fullPage: true }).catch(() => {})
  await browser.close()
}

console.log(`\n通过 ${pass} 项，失败 ${fail} 项`)
process.exit(fail === 0 ? 0 : 1)
