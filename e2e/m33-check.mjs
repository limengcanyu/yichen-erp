import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 950 } })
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
  await page.waitForTimeout(700)
}

async function rowOf(period) {
  return page.locator('.el-table__row', { hasText: period }).first()
}

async function confirmBox(action) {
  await page.waitForSelector('.el-message-box', { timeout: 8000 })
  const text = await page.locator('.el-message-box__message').innerText()
  console.log(`  [${action}] confirm:`, text.replace(/\s+/g, ' ').slice(0, 80))
  await page.click('.el-message-box__btns button:has-text("确定")')
  await page.waitForTimeout(1600)
}

try {
  await login()

  // ---------- 1 会计期间页 ----------
  await gotoPeriods()
  const headers = await page.locator('.el-table__header th').allInnerTexts()
  console.log('headers:', headers.map(h => h.trim()).filter(Boolean).join(' | '))
  console.log('含「结转损益」列 =', headers.some(h => h.includes('结转损益')))

  let row12 = await rowOf('2026-12')
  let closingCell = await row12.locator('td').nth(6).innerText()
  console.log('2026-12 结转列 =', closingCell.replace(/\s+/g, ' '))
  await page.screenshot({ path: '/tmp/m33-periods.png', fullPage: true })

  // ---------- 2 反结转 ----------
  const rollbackBtn = row12.locator('button:has-text("反结转")')
  console.log('反结转按钮数 =', await rollbackBtn.count())
  await rollbackBtn.click()
  await confirmBox('反结转')
  row12 = await rowOf('2026-12')
  closingCell = await row12.locator('td').nth(6).innerText()
  console.log('反结转后 结转列 =', closingCell.replace(/\s+/g, ' '))
  console.log('反结转后 凭证数 =', (await row12.locator('td').nth(2).innerText()).trim())
  await page.screenshot({ path: '/tmp/m33-rolledback.png', fullPage: true })

  // ---------- 3 重新结转 ----------
  await row12.getByRole('button', { name: '结转', exact: true }).click()
  await confirmBox('结转')
  row12 = await rowOf('2026-12')
  closingCell = await row12.locator('td').nth(6).innerText()
  console.log('重新结转后 结转列 =', closingCell.replace(/\s+/g, ' '))
  await page.screenshot({ path: '/tmp/m33-reclosed.png', fullPage: true })

  // ---------- 4 利润表 ----------
  await page.goto(BASE + '/finance/profit', { waitUntil: 'networkidle' })
  await page.waitForSelector('.metric', { timeout: 15000 })
  await page.waitForTimeout(800)
  const cards = await page.locator('.metric').allInnerTexts()
  console.log('利润表卡片数 =', cards.length)
  cards.forEach(c => console.log('  -', c.replace(/\s+/g, ' ')))
  await page.screenshot({ path: '/tmp/m33-profit.png', fullPage: true })

  // ---------- 5 科目余额表 ----------
  await page.goto(BASE + '/finance/balance', { waitUntil: 'networkidle' })
  await page.waitForSelector('.el-table__row', { timeout: 15000 })
  await page.waitForTimeout(700)
  const row4103 = page.locator('.el-table__row', { hasText: '本年利润' }).first()
  if (await row4103.count() > 0) {
    const cells = await row4103.locator('td').allInnerTexts()
    console.log('4103 行 =', cells.map(c => c.trim()).join(' | '))
  } else {
    console.log('4103 行：未找到（结转凭证应已生成）')
  }
  await page.screenshot({ path: '/tmp/m33-subjects.png', fullPage: true })

  const errMsgs = await page.locator('.el-message--error').count()
  console.log('页面错误提示数 =', errMsgs)
} catch (e) {
  console.log('FATAL:', e.message)
  await page.screenshot({ path: '/tmp/m33-fatal.png', fullPage: true })
} finally {
  console.log('page errors:', errors.length)
  errors.slice(0, 8).forEach(e => console.log('  -', e))
  await browser.close()
}
