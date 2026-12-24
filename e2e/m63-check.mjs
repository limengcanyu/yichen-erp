import { chromium } from 'playwright-core'

// M63 回归：委外加工费的票（docs/subcontract-invoice-design.md）
// 关键断言：结算页 5 张指标卡（应计 / 已开票 / 未开票 / 已付 / 未付，四数互不包含）；
// 供应商表与下钻抽屉都有「已开票 / 未开票」两列；体检第四条「应付已开票额与发票净额不等」不误报；
// 财务 → 发票管理能按应付总额开进项票（真机应已有一张，红冲通道打通）；委外详情显示已开票 / 未开票；
// 无接口异常。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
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

try {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 加工费结算：5 张卡 ----
  await page.goto(BASE + '/report/subcontract', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  await page.locator('.el-tabs__item', { hasText: '加工费结算' }).click()
  await page.waitForTimeout(2000)
  const pane = page.locator('.el-tab-pane:visible').first()
  const paneText = flat(await pane.innerText())

  const cards = flat(await pane.locator('.metrics').first().innerText())
  check('指标卡五张（应计 / 已开票 / 未开票 / 已付 / 未付）',
    ['应计加工费', '已开票', '未开票', '已付', '未付'].every(t => cards.includes(t)), cards.slice(0, 260))
  check('「其中逾期」收在未付卡副标题', cards.includes('其中逾期'), cards.slice(0, 260))
  check('卡片不再出现旧的四卡布局文案「含未到期部分」', !cards.includes('含未到期部分'))
  check('体检黄条不出现（四条体检全绿）', !paneText.includes('账目体检发现单笔异常'), paneText.slice(0, 160))

  const head = flat(await pane.locator('.el-table__header-wrapper').first().innerText())
  check('供应商表头含 应计 / 已开票 / 未开票 / 已付 / 未付',
    ['应计', '已开票', '未开票', '已付', '未付'].every(t => head.includes(t)), head.slice(0, 240))

  const rows = pane.locator('.el-table__body-wrapper tbody tr')
  check('结算表 1 个供应商行', (await rows.count()) === 1, `行数 ${await rows.count()}`)
  const rowText = flat(await rows.first().innerText())
  check('行内已开票 / 未开票有金额（真机已开票 50、未开票 0）',
    /¥[\d,]+\.\d\d/.test(rowText), rowText.slice(0, 200))

  // ---- 下钻抽屉：已开票 / 未开票两列 ----
  await rows.first().click()
  await page.waitForTimeout(1800)
  const drawer = page.locator('.el-drawer:visible').last()
  check('下钻抽屉打开', await drawer.isVisible())
  const drawerText = flat(await drawer.innerText())
  check('抽屉列含 已开票 / 未开票',
    drawerText.includes('已开票') && drawerText.includes('未开票'), drawerText.slice(0, 200))
  check('抽屉仍有 应付单号 / 到期日 / 已付 / 未付',
    ['应付单号', '到期日', '已付', '未付'].every(t => drawerText.includes(t)))
  check('抽屉无「开票额不等」误报', !drawerText.includes('开票额不等'))
  await page.screenshot({ path: 'e2e/m63-settlement-lines.png', fullPage: true })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)
  await page.screenshot({ path: 'e2e/m63-settlement.png', fullPage: true })

  // ---- 财务 → 发票管理：进项票列表与红冲入口 ----
  await page.goto(BASE + '/finance/invoices', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const invText = flat(await page.innerText('body'))
  check('发票管理页打开', invText.includes('发票'), invText.slice(0, 80))
  const invRows = page.locator('.el-table__body-wrapper tbody tr')
  const invRowCount = await invRows.count()
  check('发票列表有数据行', invRowCount > 0, `行数 ${invRowCount}`)
  check('列表有「红冲」按钮（进项总额票的纠错通道）', (await page.locator('button', { hasText: '红冲' }).count()) > 0)

  // ---- 采购委外详情：已开票 / 未开票 ----
  await page.goto(BASE + '/purchase/subcontracts', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const scRows = page.locator('.el-table__body-wrapper tbody tr')
  check('委外加工列表有数据行', (await scRows.count()) > 0, `行数 ${await scRows.count()}`)
  await scRows.first().locator('button', { hasText: '详情' }).click()
  await page.waitForTimeout(1500)
  const scDrawer = page.locator('.el-drawer:visible').last()
  const scText = flat(await scDrawer.innerText())
  check('委外详情有 已开票 / 未开票',
    scText.includes('已开票') && scText.includes('未开票'), scText.slice(0, 240))
  check('委外详情仍有 已计 / 已付 / 未付',
    ['已计加工费', '已付加工费', '未付加工费'].every(t => scText.includes(t)))
  await page.screenshot({ path: 'e2e/m63-subcontract-detail.png', fullPage: true })
  await page.keyboard.press('Escape')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 ' + e.message)
}

check('无页面异常 / 无未预期接口错误', errors.length === 0, errors.slice(0, 3).join(' | '))
await browser.close()
console.log(`\nM63 回归：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
