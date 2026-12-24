import { chromium } from 'playwright-core'

// M58 回归：关账前检查清单（docs/period-close-checklist-design.md）
// 关键断言：期间页每行有「检查」；抽屉给出 8 项结论与分级；未通过项能展开看单号；
// 点「关账」先查询清单、有 WARN 时必须填原因（<4 字被拦）；带原因关账成功后行上出现「已放行」；
// 反关账后「已放行」消失、期间回到未关账；无接口/页面异常。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const PERIOD = '2026-12'

const errors = []
const expectedApi = []           // 预期内的接口拒绝（短原因 10001、未放行 30002）
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

let checkCalls = 0
page.on('response', async r => {
  const u = r.url()
  if (u.includes('/finance/periods/') && u.includes('/checks')) checkCalls++
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      const isExpectedClose = u.includes('/close') && [10001, 30002].includes(body.code)
      const line = `api ${u.split('/api')[1].slice(0, 70)} code=${body.code} ${body.message || ''}`
      if (isExpectedClose) expectedApi.push(line)
      else errors.push(line)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

const rowOf = (period) => page.locator('.el-table__body tbody tr', { hasText: period }).first()

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  await page.goto(BASE + '/finance/periods', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2500)

  // ---- M32 页面主体不回归 ----
  check('期间表渲染且有「2026-12」行', (await rowOf(PERIOD).count()) > 0)
  check('工具栏仍有「刷新」按钮', (await page.getByRole('button', { name: '刷新' }).count()) > 0)
  const row = rowOf(PERIOD)
  check('未关账行的状态是「未关账」', flat(await row.innerText()).includes('未关账'))

  // ---- 打开关账检查抽屉 ----
  await row.getByRole('button', { name: '检查' }).click()
  await page.waitForTimeout(2000)
  const drawer = page.locator('.el-drawer').last()
  await drawer.waitFor({ state: 'visible', timeout: 8000 })
  const dtitle = flat(await drawer.locator('.el-drawer__header').innerText())
  check(`抽屉标题是「关账检查 · ${PERIOD}」`, dtitle.includes(`关账检查·${PERIOD}`), dtitle)
  check('点「检查」只请求了一次清单接口', checkCalls === 1, `${checkCalls} 次`)

  const dtext = flat(await drawer.innerText())
  check('判定条说明「共 8 项」', dtext.includes('共8项'), dtext.slice(0, 120))
  check('判定条点出关账例外（WARN）', dtext.includes('关账例外') || dtext.includes('例外'),
    dtext.slice(0, 160))
  check('说明里讲清 BLOCK 不给放行、WARN 要填原因',
    dtext.includes('必须先修复') && dtext.includes('原因'), dtext.slice(-260))

  const rowsInDrawer = drawer.locator('.el-table__body-wrapper tbody tr.el-table__row')
  const n = await rowsInDrawer.count()
  check('清单是 8 个检查项', n === 8, `${n} 行`)
  check('有「可放行」级别标签', (await drawer.locator('.el-tag', { hasText: '可放行' }).count()) > 0)
  check('有「必须先修」级别标签', (await drawer.locator('.el-tag', { hasText: '必须先修' }).count()) > 0)

  const unreviewed = drawer.locator('.el-table__body-wrapper tbody tr.el-table__row', { hasText: '未审核业务单据' }).first()
  const gap = drawer.locator('.el-table__body-wrapper tbody tr.el-table__row', { hasText: '存货缺口单据' }).first()
  check('「未审核业务单据」被判未通过', flat(await unreviewed.innerText()).includes('未通过'))
  check('「存货缺口单据」被判未通过', flat(await gap.innerText()).includes('未通过'))

  // 展开未审单据：明细到单号
  await unreviewed.locator('.el-table__expand-icon').click()
  await page.waitForTimeout(600)
  const detailText = flat(await drawer.innerText())
  check('展开后能看到具体单号（PO/SO/PD 之一）',
    /PO\d{8}-\d{3}|SO\d{8}-\d{3}|PD\d{8}-\d{3}/.test(detailText), detailText.slice(0, 200))

  // 展开缺口单据：明细说「缺凭证」
  await gap.locator('.el-table__expand-icon').click()
  await page.waitForTimeout(600)
  const detailText2 = flat(await drawer.innerText())
  check('缺口明细点明「缺凭证」', detailText2.includes('缺凭证'), detailText2.slice(0, 200))

  await page.screenshot({ path: 'e2e/m58-close-checklist.png', fullPage: false })

  const footerClose = drawer.locator('.el-drawer__footer').getByRole('button', { name: '关账' })
  check('抽屉页脚有「关账」按钮', (await footerClose.count()) > 0)

  // ---- 页脚关账：必须填原因，且 <4 字被拦 ----
  await footerClose.click()
  await page.waitForTimeout(1200)
  const box = page.locator('.el-message-box').last()
  await box.waitFor({ state: 'visible', timeout: 8000 })
  const boxText = flat(await box.innerText())
  check('关账前弹出「带例外关账」并要求填原因',
    boxText.includes('带例外关账') && boxText.includes('至少4个字'), boxText.slice(0, 200))
  check('弹窗复述了例外项名称', boxText.includes('未审核业务单据'), boxText.slice(0, 240))

  const textarea = box.locator('textarea')
  check('原因输入是多行文本框', (await textarea.count()) > 0)
  await textarea.fill('太短')
  await box.getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(800)
  const errmsg = flat(await box.locator('.el-message-box__errormsg').innerText().catch(() => ''))
  check('原因不足 4 字被前端拦下', errmsg.includes('至少4个字'), errmsg)

  // 取消：期间仍是未关账
  await box.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(800)
  check('取消后没有发出关账请求（仍是未关账）',
    flat(await rowOf(PERIOD).innerText()).includes('未关账'))

  await drawer.locator('.el-drawer__close-btn').click()
  await page.waitForTimeout(600)

  // ---- 行内关账：同样走清单 ----
  await rowOf(PERIOD).getByRole('button', { name: '关账' }).click()
  await page.waitForTimeout(1800)
  const box2 = page.locator('.el-message-box').last()
  await box2.waitFor({ state: 'visible', timeout: 8000 })
  check('行内「关账」也先查清单再要求填原因',
    flat(await box2.innerText()).includes('带例外关账'), flat(await box2.innerText()).slice(0, 120))

  // ---- 填合法原因：关账成功 + 已放行标签 ----
  const reason = 'E2E 验收：演示数据有未审单据与缺口，确认不影响报表口径'
  await box2.locator('textarea').fill(reason)
  await box2.getByRole('button', { name: '确定' }).click()
  await page.waitForTimeout(3000)
  const afterClose = flat(await rowOf(PERIOD).innerText())
  check('关账成功：状态变「已关账」', afterClose.includes('已关账'), afterClose.slice(0, 160))
  check('关账成功：行上出现「已放行」标签',
    (await rowOf(PERIOD).locator('.el-tag', { hasText: '已放行' }).count()) === 1)

  await page.screenshot({ path: 'e2e/m58-force-closed.png', fullPage: false })

  // ---- 反关账还原（走接口，避免再点一堆弹窗） ----
  const token = await page.evaluate(() => localStorage.getItem('token'))
  const resp = await page.request.post(`${BASE}/api/v1/finance/periods/${PERIOD}/reopen`, {
    headers: { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' },
    data: { reason: 'M58 浏览器回归：验证「已放行」标签后还原为未关账' },
  })
  const rj = await resp.json()
  check('通过接口反关账成功', rj.code === 0, `${rj.code} ${rj.message || ''}`)
  await page.reload({ waitUntil: 'networkidle' })
  await page.waitForTimeout(2000)
  const afterReopen = flat(await rowOf(PERIOD).innerText())
  check('反关账后回到「未关账」', afterReopen.includes('未关账'), afterReopen.slice(0, 160))
  // 注意：反关原因文字里可能含有「已放行」，所以只看标签元素，不看整行文本
  check('反关账后「已放行」标签消失',
    (await rowOf(PERIOD).locator('.el-tag', { hasText: '已放行' }).count()) === 0, afterReopen.slice(0, 160))

  // ---- 无异常 ----
  const apiErr = errors.filter(e => e.startsWith('api '))
  check('无接口错误', apiErr.length === 0, apiErr.slice(0, 3).join(' | '))
  check('无页面异常', errors.filter(e => e.startsWith('pageerror')).length === 0,
    errors.filter(e => e.startsWith('pageerror')).slice(0, 2).join(' | '))
  console.log(`预期内的接口拒绝 ${expectedApi.length} 次：${expectedApi.slice(0, 2).join(' | ')}`)
} finally {
  await browser.close()
}

console.log(`\n通过 ${pass}，失败 ${fail}`)
if (errors.length) console.log('捕获到的错误：\n' + errors.slice(0, 10).join('\n'))
process.exit(fail === 0 ? 0 : 1)
