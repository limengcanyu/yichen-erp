import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1440, height: 900 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

async function login() {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
}

async function gotoPeriods() {
  await page.goto(BASE + '/finance/periods', { waitUntil: 'networkidle' })
  await page.waitForSelector('.el-table__row', { timeout: 15000 })
  await page.waitForTimeout(600)
}

try {
  await login()
  await gotoPeriods()
  const rows = await page.locator('.el-table__row').count()
  const firstPeriod = await page.locator('.el-table__row').first().locator('td').first().innerText()
  console.log('rows=' + rows, 'first=' + firstPeriod)
  await page.screenshot({ path: '/tmp/m32-periods.png', fullPage: true })

  // 关账 2026-11（若已关则跳过）
  const row11 = page.locator('.el-table__row', { hasText: '2026-11' }).first()
  const closeBtn = row11.locator('button:has-text("关账")')
  if (await closeBtn.count() > 0) {
    await closeBtn.click()
    await page.waitForSelector('.el-message-box', { timeout: 8000 })
    const boxText = await page.locator('.el-message-box__message').innerText()
    console.log('confirm:', boxText.replace(/\n/g, ' ').slice(0, 90))
    await page.screenshot({ path: '/tmp/m32-close-confirm.png' })
    await page.click('.el-message-box__btns button:has-text("确定")')
    await page.waitForTimeout(1500)
  }
  const status11 = await row11.locator('.el-tag').first().innerText()
  console.log('2026-11 status after close =', status11)
  await page.screenshot({ path: '/tmp/m32-closed.png', fullPage: true })

  // 反关账：prompt 填原因
  const reopenBtn = row11.locator('button:has-text("反关账")')
  if (await reopenBtn.count() > 0) {
    await reopenBtn.click()
    await page.waitForSelector('.el-message-box__input input', { timeout: 8000 })
    await page.fill('.el-message-box__input input', '浏览器回归：确认反关账留痕')
    await page.screenshot({ path: '/tmp/m32-reopen-prompt.png' })
    await page.click('.el-message-box__btns button:has-text("确定")')
    await page.waitForTimeout(1500)
  }
  const status11b = await row11.locator('.el-tag').first().innerText()
  const reasonCell = await row11.locator('td').nth(7).innerText()
  console.log('2026-11 status after reopen =', status11b, '| reason cell =', reasonCell)
  await page.screenshot({ path: '/tmp/m32-reopened.png', fullPage: true })

  const errRows = await page.locator('.el-message--error').count()
  console.log('error messages on page =', errRows)
} catch (e) {
  console.log('FATAL:', e.message)
  await page.screenshot({ path: '/tmp/m32-fatal.png', fullPage: true })
} finally {
  console.log('page errors:', errors.length)
  errors.slice(0, 8).forEach(e => console.log('  -', e))
  await browser.close()
}
