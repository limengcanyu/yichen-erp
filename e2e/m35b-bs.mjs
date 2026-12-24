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

  await page.goto(BASE + '/finance/balance-sheet', { waitUntil: 'networkidle' })
  await page.waitForSelector('.report', { timeout: 15000 })
  await page.fill('input[placeholder="报表日（默认今天）"]', '2026-12-31')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1200)

  console.log('[1] 期间提示:', (await page.locator('.hint').innerText()).replace(/\s+/g, ' '))
  console.log('[1] 平衡标签:', (await page.locator('.flag').innerText()).trim())
  const rows = await page.locator('.sheet .col').nth(1).locator('tbody tr').allInnerTexts()
  rows.forEach(r => console.log('     ' + r.replace(/\s+/g, ' ').trim()))

  await page.screenshot({ path: '/tmp/m35b-bs-after.png', fullPage: true })

  console.log('[!] 错误提示 =', await page.locator('.el-message--error').count())
  console.log('[!] 控制台错误 =', errors.length ? errors.slice(0, 3) : '无')
} finally {
  await browser.close()
}
