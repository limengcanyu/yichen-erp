import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

const dump = async (tag) => {
  const heads = await page.locator('tr.sec-head').allInnerTexts()
  const empties = await page.locator('tr.empty').count()
  const foot = await page.locator('tfoot tr').allInnerTexts()
  const flag = (await page.locator('.flag').innerText()).trim()
  const hint = (await page.locator('.hint').innerText()).trim()
  console.log(`[${tag}] 区间=${hint} | 平衡标签=${flag} | 节= ${heads.map(h => h.replace(/\s+/g, ' ')).join(' / ')}`)
  console.log(`[${tag}] 无发生行=${empties} | 底部: ${foot.map(f => f.replace(/\s+/g, ' ')).join(' | ')}`)
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // 侧边菜单入口（M34 的坑：路由 + menus 两处都要加）
  await page.waitForTimeout(1500)
  const menuCount = await page.locator('.el-menu li:has-text("现金流量表")').count()
  console.log('[0] 侧边菜单「现金流量表」:', menuCount > 0 ? '存在' : '缺失')

  await page.goto(BASE + '/finance/cash-flow', { waitUntil: 'networkidle' })
  await page.waitForSelector('table.flow', { timeout: 15000 })
  await page.waitForTimeout(1000)
  await dump('本月')
  await page.screenshot({ path: '/tmp/m36-cashflow-month.png', fullPage: true })

  // 切到 11 月：区间覆盖期初日 11-30，期初仍必须是 20000、流量仍 0
  const inputs = page.locator('.el-date-editor input')
  await inputs.nth(0).fill('2026-11-01')
  await inputs.nth(1).fill('2026-11-30')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1200)
  await dump('11月')
  await page.screenshot({ path: '/tmp/m36-cashflow-nov.png', fullPage: true })

  // 本年
  await page.click('button:has-text("本年")')
  await page.waitForTimeout(1200)
  await dump('本年')

  console.log('[!] 错误提示 =', await page.locator('.el-message--error').count())
  console.log('[!] console/pageerror =', errors.length ? errors.slice(0, 5) : '无')
} finally {
  await browser.close()
}
