import { chromium } from 'playwright-core'

// M68 回归：序列号冻结生效（yichen-erp/docs/serial-freeze-design.md）
// 关键断言：点「冻结」弹的是带输入框的 prompt（不是原来的确认框），空原因点确定被拦、
// 填原因后列表标签变红且悬浮能看到原因与日期，解冻走确认框并恢复「可用」。
// 契约断言：全程 0 个 code≠0 —— 若前端还在用 query 传 status，冻结会被后端 10001 拒掉，这里必然 RED。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const TARGET = process.env.M68_SN || 'SN2026-A003'
const REASON = 'M68 回归：客户投诉异响'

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
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click("button.submit")
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 序列号档案页 ----
  await page.goto(BASE + '/base/serials', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  let row = page.locator('.el-table__row', { hasText: TARGET }).first()
  check(`序列号 ${TARGET} 在列表里`, (await row.count()) > 0, '')
  check('初始状态为「可用」', flat(await row.innerText()).includes('可用'), flat(await row.innerText()).slice(0, 60))

  // ---- 点冻结：必须是 prompt，空原因要被拦 ----
  await row.locator('button', { hasText: '冻结' }).first().click()
  await page.waitForTimeout(700)
  const dialog = page.locator('.el-message-box:visible').first()
  check('弹窗标题是「冻结序列号」', flat(await dialog.innerText()).includes('冻结序列号'),
    flat(await dialog.innerText()).slice(0, 40))
  const input = dialog.locator('input').first()
  check('弹窗里带原因输入框', (await input.count()) > 0, '')

  await dialog.locator('button:has-text("确定")').first().click()
  await page.waitForTimeout(600)
  const err = dialog.locator('.el-message-box__errormsg')
  check('空原因点确定被拦（提示「请填写冻结原因」）',
    (await err.count()) > 0 && flat(await err.innerText()).includes('请填写冻结原因'),
    (await err.count()) > 0 ? flat(await err.innerText()) : '无错误提示')
  check('被拦时弹窗没有关掉', (await dialog.count()) > 0, '')
  await page.screenshot({ path: 'e2e/m68-01-freeze-prompt.png' })

  // ---- 填原因后冻结成功 ----
  await input.fill(REASON)
  await dialog.locator('button:has-text("确定")').first().click()
  await page.waitForTimeout(1200)
  const successToast = page.locator('.el-message--success')
  check('提示「已冻结」', (await successToast.count()) > 0 && flat(await successToast.first().innerText()).includes('已冻结'),
    (await successToast.count()) > 0 ? flat(await successToast.first().innerText()) : '无成功提示')

  await page.waitForTimeout(600)
  row = page.locator('.el-table__row', { hasText: TARGET }).first()
  const rowText = flat(await row.innerText())
  check('列表状态变「冻结」', rowText.includes('冻结'), rowText.slice(0, 60))

  // ---- 悬浮 tag 看得到原因与日期 ----
  const tag = row.locator('.el-tag', { hasText: '冻结' }).first()
  await tag.hover()
  await page.waitForTimeout(900)
  const tips = page.locator('.el-popper:visible')
  const tipText = (await tips.count()) > 0 ? flat(await tips.first().innerText()) : ''
  check('悬浮提示带冻结原因', tipText.includes(flat(REASON)), tipText.slice(0, 60))
  check('悬浮提示带冻结日期', /\d{4}-\d{2}-\d{2}/.test(tipText), tipText.slice(0, 60))
  await page.screenshot({ path: 'e2e/m68-02-frozen-row.png' })

  // ---- 解冻：走确认框，状态恢复 ----
  await row.locator('button', { hasText: '解冻' }).first().click()
  await page.waitForTimeout(700)
  const confirmBox = page.locator('.el-message-box:visible').first()
  check('解冻弹的是确认框（无输入框）', (await confirmBox.innerText()).includes('解冻确认')
    && (await confirmBox.locator('input:visible').count()) === 0, flat(await confirmBox.innerText()).slice(0, 40))
  await confirmBox.locator('button:has-text("确定")').first().click()
  await page.waitForTimeout(1200)
  row = page.locator('.el-table__row', { hasText: TARGET }).first()
  check('解冻后状态回「可用」', flat(await row.innerText()).includes('可用'), flat(await row.innerText()).slice(0, 60))
  await page.screenshot({ path: 'e2e/m68-03-unfrozen.png' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  check('全程无接口异常（code≠0）', errors.filter(x => x.startsWith('api')).length === 0,
    errors.filter(x => x.startsWith('api')).slice(0, 2).join(' | '))
  check('全程无 pageerror', errors.filter(x => x.startsWith('pageerror')).length === 0,
    errors.filter(x => x.startsWith('pageerror')).slice(0, 2).join(' | '))
  console.log(`\n===== ${pass} OK / ${fail} FAIL =====`)
  await browser.close()
}
