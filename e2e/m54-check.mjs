import { chromium } from 'playwright-core'

// M54 回归：库存期初单（docs/stock-opening-design.md）
// 关键断言：侧栏入口存在（坑 49 三处同批）、只读视图数字与真机一致、
// 差额只提示不阻止、重建进入编辑态能回填、保存链路可整单重存、明细行数可增删。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
let openingCalls = 0
page.on('response', async r => {
  if (r.url().includes('/inventory/stocks/opening')) openingCalls++
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 70)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = (s) => String(s).replace(/\s+/g, '')
const sideText = async () => flat(await page.locator('.side-menu').innerText())

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 侧栏入口（坑 49：权限 + 路由 + 手写 menus 三处） ----
  let side = await sideText()
  if (!side.includes('库存期初')) {
    await page.locator('.side-menu').getByText('库存管理', { exact: false }).first().click().catch(() => {})
    await page.waitForTimeout(600)
    side = await sideText()
  }
  check('侧栏有「库存期初」入口', side.includes('库存期初'), side.slice(0, 120))

  // ---- 进页面 ----
  await page.goto(BASE + '/inventory/opening', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2000)
  check('调用了期初接口', openingCalls > 0, `${openingCalls} 次`)
  const title = flat(await page.locator('.el-card').first().innerText())
  check('顶部说明含「不出凭证」', title.includes('不出凭证'))
  check('顶部说明含存货科目 1403/1405', title.includes('1403') && title.includes('1405'))

  // ---- 只读视图 ----
  const summary = flat(await page.locator('.summary').innerText())
  check('只读视图：启用期间 2026-12', summary.includes('2026-12'), summary.slice(0, 120))
  check('只读视图：期初日期 2026-11-30', summary.includes('2026-11-30'))
  check('只读视图：明细 2 行', summary.includes('明细行数2'), summary)
  check('只读视图：合计数量 150', summary.includes('150'))
  check('只读视图：期初金额 1,500.00', summary.includes('1,500.00'), summary)

  const gridRows = await page.locator('.grid tbody tr').count()
  check('明细表格 2 行', gridRows === 2, `${gridRows} 行`)
  const gridText = flat(await page.locator('.grid').innerText())
  check('批次空的显示为 DEFAULT', gridText.includes('DEFAULT'))
  check('物料编码出现在明细里', gridText.includes('M54-QC-MAT'))
  check('金额列 1,000.00 / 500.00', gridText.includes('1,000.00') && gridText.includes('500.00'))

  // ---- 差额提示（真机没有期初凭证，差额 = 1500） ----
  const warns = await page.locator('.later').allInnerTexts()
  const warnText = flat(warns.join(' '))
  check('有差额警示条', warns.length > 0, warnText.slice(0, 100))
  check('警示条说明「相差 1,500.00」', warnText.includes('1,500.00'), warnText)
  check('有后续业务时不该出现重建禁用（laterTxCount=0）',
    !warnText.includes('期初已不可重建'), warnText.slice(0, 80))

  await page.screenshot({ path: 'e2e/m54-stock-opening.png', fullPage: true })

  // ---- 重建进入编辑态 ----
  const rebuild = page.locator('.toolbar button', { hasText: '重建期初' })
  check('重建按钮存在且可用', await rebuild.count() === 1 && await rebuild.isEnabled())
  await rebuild.click()
  await page.waitForTimeout(800)
  check('编辑态出现启用期间选择', await page.locator('.el-date-editor').count() > 0)
  const editRows = await page.locator('.grid tbody tr').count()
  check('编辑态回填 2 行', editRows === 2, `${editRows} 行`)
  const editText = flat(await page.locator('.grid').innerText())
  check('编辑态回填了物料', editText.includes('M54-QC-MAT'), editText.slice(0, 120))
  // 批次与数量在 input 里，innerText 看不到，必须读 inputValue
  const firstRowInputs = await page.locator('.grid tbody tr').first().locator('input')
    .evaluateAll(els => els.map(e => e.value))
  check('编辑态回填批次 QC-B1', firstRowInputs.includes('QC-B1'), firstRowInputs.join('|'))
  check('编辑态回填数量 100 / 单价 10',
    firstRowInputs.some(v => Number(v) === 100) && firstRowInputs.some(v => Number(v) === 10),
    firstRowInputs.join('|'))
  const totals = flat(await page.locator('.totals').innerText())
  check('编辑态合计金额 1,500.00', totals.includes('1,500.00'), totals)
  check('编辑态合计数量 150', totals.includes('150'), totals)

  // ---- 增删行 ----
  await page.locator('button', { hasText: '+ 加一行' }).click()
  await page.waitForTimeout(300)
  check('加一行后 3 行', await page.locator('.grid tbody tr').count() === 3)
  const delBtns = page.locator('.grid tbody tr').last().locator('button', { hasText: '删' })
  await delBtns.click()
  await page.waitForTimeout(300)
  check('删一行后回到 2 行', await page.locator('.grid tbody tr').count() === 2)

  // ---- 原值重存（整单重建链路） ----
  await page.locator('button', { hasText: '保存期初' }).click()
  await page.waitForTimeout(2500)
  const backText = flat(await page.locator('.el-card').first().innerText())
  check('保存成功后回到只读视图', backText.includes('明细行数2'), backText.slice(0, 140))
  check('保存后金额仍是 1,500.00', backText.includes('1,500.00'))

  // ---- 无前端错误 ----
  check('无 pageerror / console error / api 非 0', errors.length === 0, errors.slice(0, 3).join(' | '))
  await page.screenshot({ path: 'e2e/m54-stock-opening-after-save.png', fullPage: true })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常: ' + e.message)
  await page.screenshot({ path: 'e2e/m54-error.png', fullPage: true }).catch(() => {})
} finally {
  await browser.close()
  console.log(`\n通过 ${pass} / 失败 ${fail}`)
  process.exit(fail ? 1 : 0)
}
