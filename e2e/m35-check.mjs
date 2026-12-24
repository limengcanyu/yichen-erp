import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 1000 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

async function login() {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
}

try {
  await login()

  // ---------- 1 资产负债表页 ----------
  await page.goto(BASE + '/finance/balance-sheet', { waitUntil: 'networkidle' })
  await page.waitForSelector('.report', { timeout: 15000 })
  await page.waitForTimeout(800)

  const cols = (await page.locator('.col-title').allInnerTexts()).map(t => t.trim())
  console.log('[1] 两栏标题:', cols.join(' | '))
  const flag = (await page.locator('.flag').innerText()).trim()
  console.log('[1] 平衡标签:', flag)
  const hint = (await page.locator('.hint').innerText()).replace(/\s+/g, ' ')
  console.log('[1] 期间提示:', hint)

  // 左栏（资产）
  const rows = await page.locator('.sheet .col').first().locator('tbody tr').allInnerTexts()
  console.log('[1] 左栏行:')
  rows.forEach(r => console.log('    ', r.replace(/\s+/g, ' ').trim()))

  // 右栏（负债和权益）
  const rowsR = await page.locator('.sheet .col').nth(1).locator('tbody tr').allInnerTexts()
  console.log('[1] 右栏行:')
  rowsR.forEach(r => console.log('    ', r.replace(/\s+/g, ' ').trim()))

  console.log('[1] 未归集提示:', await page.locator('.unmapped').count())
  await page.screenshot({ path: '/tmp/m35-balance-sheet.png', fullPage: true })

  // ---------- 2 切报表日到 2026-11-30 ----------
  await page.fill('input[placeholder="报表日（默认今天）"]', '2026-11-30')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1200)
  const flag2 = (await page.locator('.flag').innerText()).trim()
  const hint2 = (await page.locator('.hint').innerText()).replace(/\s+/g, ' ')
  const totalRow = await page.locator('.sheet .col').first().locator('tr.total').innerText()
  console.log('[2] 2026-11-30 平衡:', flag2, '|', hint2)
  console.log('[2] 资产合计:', totalRow.replace(/\s+/g, ' ').trim())
  await page.screenshot({ path: '/tmp/m35-balance-sheet-1130.png', fullPage: true })

  const errBox = await page.locator('.el-message--error').count()
  console.log('[!] 错误提示组件 =', errBox)
  console.log('[!] 控制台/页面错误 =', errors.length ? errors.slice(0, 5) : '无')
} finally {
  await browser.close()
}
