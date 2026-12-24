import { chromium } from 'playwright-core'
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1080 }, deviceScaleFactor: 2 })
await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
await page.fill('input[placeholder="请输入用户名"]', 'admin')
await page.fill('input[placeholder="请输入密码"]', 'admin123')
await page.click('button.submit')
await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
await page.goto(BASE + '/finance/assets', { waitUntil: 'networkidle' })
await page.waitForTimeout(2000)
await page.screenshot({ path: '/tmp/m39-assets.png' })
await page.locator('button:has-text("月度折旧")').first().click()
await page.waitForTimeout(1600)
await page.screenshot({ path: '/tmp/m39-depreciation.png' })
await browser.close()
console.log('shots done')
