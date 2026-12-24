import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 1100 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

try {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  await page.goto(BASE + '/finance/periods', { waitUntil: 'networkidle' })
  await page.waitForSelector('.year-item', { timeout: 15000 })
  await page.waitForTimeout(900)

  const title = (await page.locator('.card-title').innerText()).trim()
  console.log('[1] 区块标题:', title)

  const cards = await page.locator('.year-item').all()
  console.log('[1] 年度卡片数:', cards.length)
  for (const c of cards) {
    const no = (await c.locator('.year-no').innerText()).trim()
    const tag = (await c.locator('.el-tag').innerText()).trim()
    const amt = (await c.locator('.amt').innerText()).trim()
    const vno = (await c.locator('.vno').count()) ? (await c.locator('.vno').innerText()).trim() : '-'
    const block = (await c.locator('.year-block').count()) ? (await c.locator('.year-block').first().innerText()).trim() : '-'
    const btns = (await c.locator('.year-actions button').allInnerTexts()).map(t => t.trim()).join('/')
    const dots = (await c.locator('.dot').evaluateAll(els => els.map(e => e.className.split(' ').pop()))).join(',')
    console.log(`    ${no} | ${tag} | ${amt} | ${vno} | dots=${dots} | 按钮=${btns}`)
    console.log(`       提示: ${block}`)
  }

  // 月度表格仍在
  const periodRows = await page.locator('.el-table__body tr').count()
  const headers = (await page.locator('.el-table__header th').allInnerTexts()).map(t => t.trim()).filter(Boolean)
  console.log('[2] 月度表格行数:', periodRows, '| 表头:', headers.join(' / '))

  await page.screenshot({ path: '/tmp/m35b-periods-year.png', fullPage: true })

  // 侧边菜单仍在（不新增页面，但确认没被顶掉）
  const menuItem = await page.locator('.el-menu li:has-text("会计期间")').count()
  console.log('[3] 侧边菜单「会计期间」:', menuItem > 0 ? '存在' : '缺失')

  const errBox = await page.locator('.el-message--error').count()
  console.log('[!] 错误提示组件 =', errBox)
  console.log('[!] 控制台/页面错误 =', errors.length ? errors.slice(0, 5) : '无')
} finally {
  await browser.close()
}
