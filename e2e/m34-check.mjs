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

try {
  await login()

  // ---------- 1 期初余额页：已录入态 ----------
  await page.goto(BASE + '/finance/opening', { waitUntil: 'networkidle' })
  await page.waitForSelector('.el-descriptions', { timeout: 15000 })
  await page.waitForTimeout(700)
  const desc = (await page.locator('.el-descriptions').innerText()).replace(/\s+/g, ' ')
  console.log('[1] 摘要:', desc)
  const rows = await page.locator('.el-table__row').count()
  console.log('[1] 明细行数 =', rows)
  console.log('[1] 有「重建期初」按钮 =', await page.locator('button:has-text("重建期初")').count())
  console.log('[1] 警示条 =', (await page.locator('.later').count()) ? (await page.locator('.later').innerText()).replace(/\s+/g, ' ').slice(0, 70) : '无')
  await page.screenshot({ path: '/tmp/m34-opening-saved.png', fullPage: true })

  // ---------- 2 编辑态 ----------
  await page.locator('.toolbar button:has-text("重建期初")').click()
  await page.waitForTimeout(600)
  const totals = (await page.locator('.totals').innerText()).replace(/\s+/g, ' ')
  console.log('[2] 合计条:', totals)
  const editRows = await page.locator('.grid .el-table__row').count()
  console.log('[2] 编辑行数 =', editRows)
  console.log('[2] 期初日期提示 =', (await page.locator('.form-line .sub').innerText()).replace(/\s+/g, ' '))
  await page.screenshot({ path: '/tmp/m34-opening-edit.png', fullPage: true })

  // ---------- 3 取消回只读 ----------
  await page.locator('button:has-text("取消")').click()
  await page.waitForTimeout(800)
  console.log('[3] 取消后回到摘要 =', await page.locator('.el-descriptions').count())

  // ---------- 4 余额表三段式 ----------
  await page.goto(BASE + '/finance/balance', { waitUntil: 'networkidle' })
  await page.waitForSelector('.el-table__row', { timeout: 15000 })
  await page.waitForTimeout(800)
  // 选 2026-12 区间：期间视图下才带期初（from 为空时无期初，静态口径见设计 §5）
  await page.fill('input[placeholder="开始日期"]', '2026-12-01')
  await page.fill('input[placeholder="结束日期"]', '2026-12-31')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(400)
  await page.locator('.toolbar button:has-text("查询")').click()
  await page.waitForTimeout(1200)
  const headers = (await page.locator('.el-table__header th').allInnerTexts()).map(h => h.trim()).filter(Boolean)
  console.log('[4] 表头:', headers.join(' | '))
  for (const code of ['1002', '1122', '2202']) {
    const row = page.locator('.el-table__row', { hasText: code }).first()
    if (await row.count()) {
      const cells = (await row.locator('td').allInnerTexts()).map(t => t.replace(/\s+/g, ' ').trim())
      console.log(`[4] ${code}:`, cells.join(' | '))
    }
  }
  await page.screenshot({ path: '/tmp/m34-balance.png', fullPage: true })

  const errBox = await page.locator('.el-message--error').count()
  console.log('[!] 页面错误提示组件 =', errBox)
  console.log('[!] 控制台/页面错误 =', errors.length ? errors.slice(0, 5) : '无')
} finally {
  await browser.close()
}
