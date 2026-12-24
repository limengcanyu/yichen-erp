import { chromium } from 'playwright-core'

// M50 回归：经营分析页「应收应付账龄」tab 改造后的表现。
// 关键断言：账龄与逾期是两个数、四档之和等于未结合计、基准切换生效、关键字过滤、明细抽屉、只看逾期。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1150 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
const agingCalls = []
page.on('response', async r => {
  if (r.url().includes('/reports/aging')) agingCalls.push(r.url())
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 60)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const num = (s) => { const t = String(s).trim(); if (!/[\d]/.test(t)) return 0; return Number(t.replace(/[^\d.-]/g, '')) }
const rows = () => page.locator('.el-table__body:visible tbody tr')

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1000)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 打开经营分析页（账龄是第一个 tab）----
  await page.goto(BASE + '/report/analysis', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)

  const header = (await page.locator('.el-table__header:visible').first().innerText()).replace(/\s+/g, ' ')
  check('表头含账龄四档', ['0-30 天', '31-60 天', '61-90 天', '90 天以上'].every(h => header.includes(h)), header)
  check('表头含「未结合计」与「其中逾期」', header.includes('未结合计') && header.includes('其中逾期'))
  check('表头含「最长逾期」（逾期与账龄分开列）', header.includes('最长逾期'))

  const rowCount = await rows().count()
  check('应收账龄有数据行', rowCount > 0, `${rowCount} 行`)

  // ---- 四档之和 = 未结合计（合计条）----
  const sumText = (await page.locator('.sum-bar').innerText()).replace(/\s+/g, ' ')
  const m = sumText.match(/0-30\s*([\d,.\u2014-]+)\s*31-60\s*([\d,.\u2014-]+)\s*61-90\s*([\d,.\u2014-]+)\s*90 以上\s*([\d,.\u2014-]+)\s*未结\s*([\d,.\u2014-]+)/)
  check('四档合计条存在', !!m, sumText.slice(0, 160))
  if (m) {
    const b = [num(m[1]), num(m[2]), num(m[3]), num(m[4])]
    const total = num(m[5])
    const sum = b.reduce((a, x) => a + x, 0)
    check('四档之和等于未结合计', Math.abs(sum - total) < 0.01, `${sum} vs ${total}`)
  }

  // ---- 账龄 ≠ 逾期：明细里应能看到「账龄小、逾期大」的行 ----
  await rows().first().getByRole('button', { name: '明细' }).click()
  await page.waitForTimeout(1200)
  const drawer = page.locator('.el-drawer:visible')
  check('明细抽屉能打开', await drawer.count() > 0)
  const drawerText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('明细抽屉含「账龄」「逾期」「未结」列', /账龄/.test(drawerText) && /逾期/.test(drawerText) && /未结/.test(drawerText), drawerText.slice(0, 160))
  const drawerRows = await page.locator('.el-drawer:visible .el-table__body tbody tr').count()
  check('明细抽屉有数据行', drawerRows > 0, `${drawerRows} 行`)
  // 抽屉里「已核销 + 未结 = 原始金额」这一眼可对
  const firstLine = (await page.locator('.el-drawer:visible .el-table__body tbody tr').first().innerText()).replace(/\s+/g, ' ')
  check('明细行含业务日期与到期日（账龄基准可解释）', /\d{4}-\d{2}-\d{2}/.test(firstLine), firstLine.slice(0, 140))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---- 账龄基准切换：按到期日后分档必须变化 ----
  const beforeSwitch = await page.locator('.sum-bar').innerText()
  await page.locator('.el-radio-button__inner', { hasText: '按到期日' }).first().click()
  await page.waitForTimeout(1500)
  const afterSwitch = await page.locator('.sum-bar').innerText()
  check('切到「按到期日」后分档结果变化', beforeSwitch !== afterSwitch,
    `${beforeSwitch.replace(/\s+/g, ' ')} → ${afterSwitch.replace(/\s+/g, ' ')}`)
  check('切到「按到期日」后请求带 basis=DUE_DATE', agingCalls.some(u => u.includes('basis=DUE_DATE')), agingCalls.slice(-3).join(' | '))
  await page.locator('.el-radio-button__inner', { hasText: '按业务日期' }).first().click()
  await page.waitForTimeout(1200)

  // ---- 应付账龄 ----
  await page.locator('.el-radio-button__inner', { hasText: '应付账龄' }).first().click()
  await page.waitForTimeout(1500)
  const apRows = await rows().count()
  check('应付账龄有数据行', apRows > 0, `${apRows} 行`)
  const apText = (await page.locator('.el-table__body:visible').first().innerText()).replace(/\s+/g, ' ')
  check('应付侧显示的是供应商（含 SUP 编码）', /SUP/.test(apText), apText.slice(0, 160))

  // ---- 关键字过滤 ----
  await page.fill('input[placeholder="编码 / 名称"]', '鑫达')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1500)
  const kwRows = await rows().count()
  const kwText = (await page.locator('.el-table__body:visible').first().innerText()).replace(/\s+/g, ' ')
  check('关键字「鑫达」只剩一家', kwRows === 1 && kwText.includes('鑫达'), `${kwRows} 行 / ${kwText.slice(0, 120)}`)
  await page.fill('input[placeholder="编码 / 名称"]', '')
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1200)

  // ---- 只看逾期 ----
  const allRows = await rows().count()
  await page.locator('.el-checkbox', { hasText: '只看逾期' }).first().click()
  await page.waitForTimeout(1500)
  const overdueRows = await rows().count()
  check('「只看逾期」后行数不增加', overdueRows <= allRows, `${allRows} → ${overdueRows}`)
  const overdueCells = await page.locator('.el-table__body:visible tbody tr td:nth-child(7)').allInnerTexts()
  const allOverdue = overdueCells.every(t => num(t) > 0)
  check('只看逾期：每行的「其中逾期」都 > 0', allOverdue, overdueCells.join(' | ').slice(0, 120))

  check('无接口错误 / 前端异常', errors.length === 0, errors.slice(0, 3).join(' ; '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
} finally {
  console.log(`\n===== M50 回归：${pass} OK / ${fail} FAIL =====`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
