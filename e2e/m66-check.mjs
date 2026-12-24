import { chromium } from 'playwright-core'

// M66 回归：MES 自制成品序列号采集（yichen-mes/docs/serial-production-design.md）
// 关键断言：SERIAL 物料的工单点「完工」先弹采号框（不是原来那个确认框）；
// 采号框提示应填个数、实时计数随输入变化、个数不符不许提交；
// 提交后工单变「已完工」，详情抽屉能列出已申报的号。
// 全程无接口异常（code≠0）、无 pageerror。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5174'
// 由 /tmp/m66_wo2.py 造好的待完工工单（plan=2，任务已报满，未完工）
const TARGET_DOC = process.env.M66_DOC || 'WO202612240003'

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
      if (body.code === 30039) return // 预期内：带缺口先试 force=false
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
  await page.fill('input[placeholder="用户名"]', 'admin')
  await page.fill('input[placeholder="密码"]', 'admin123')
  await page.click('button:has-text("登录")')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 工单页 ----
  await page.goto(BASE + '/execution/wo', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const row = page.locator('.el-table__row', { hasText: TARGET_DOC }).first()
  check(`工单 ${TARGET_DOC} 在列表里`, (await row.count()) > 0, '')

  // ---- 点完工：应弹采号框（而不是确认框）----
  await row.locator('button', { hasText: '完工' }).first().click()
  await page.waitForTimeout(900)
  const serialDlg = page.locator('.el-dialog:visible', { hasText: '序列号采集' }).first()
  check('点完工先弹「序列号采集」', (await serialDlg.count()) > 0, '')
  const dlgText = flat(await serialDlg.innerText().catch(() => ''))
  check('弹窗写明应填 2 个号', dlgText.includes('本次完工2台，需要2个号'), dlgText.slice(0, 160))
  check('初始计数为 0 且标红不一致', dlgText.includes('当前0个') && dlgText.includes('不一致'), dlgText.slice(0, 200))

  const textarea = serialDlg.locator('textarea').first()
  await textarea.fill('SN2026-M66-F')
  await page.waitForTimeout(400)
  const t1 = flat(await serialDlg.innerText())
  check('填 1 个时计数跟着变成 1', t1.includes('当前1个'), t1.slice(0, 200))

  // 个数不符时点确定：应被前端拦下，弹窗不关
  await serialDlg.locator('.el-dialog__footer button', { hasText: '确定并完工' }).click()
  await page.waitForTimeout(700)
  const warn = flat(await page.locator('.el-message').first().innerText().catch(() => ''))
  check('个数不符被拦（提示 2 个）', warn.includes('需要2个序列号'), warn.slice(0, 120))
  check('被拦时采号框仍在', (await page.locator('.el-dialog:visible', { hasText: '序列号采集' }).count()) > 0, '')

  // 重复号也要被拦
  await textarea.fill('SN2026-M66-F\nSN2026-M66-F')
  await page.waitForTimeout(400)
  const dupText = flat(await serialDlg.innerText())
  check('重复号在弹窗内直接标出', dupText.includes('重复：SN2026-M66-F'), dupText.slice(0, 200))

  // 填满 2 个不同号（换行分隔，模拟 Excel 粘贴一列）
  await textarea.fill('SN2026-M66-F\nSN2026-M66-G')
  await page.waitForTimeout(400)
  const t2 = flat(await serialDlg.innerText())
  check('2 个号时提示数量一致', t2.includes('数量一致'), t2.slice(0, 200))

  await serialDlg.locator('.el-dialog__footer button', { hasText: '确定并完工' }).click()
  await page.waitForTimeout(700)

  // ---- 第一道确认框：「确认完工工单 xx 吗？」----
  const box = page.locator('.el-message-box:visible').first()
  check('采号后仍有二次确认', (await box.count()) > 0, '')
  await box.locator('button', { hasText: '确定' }).first().click()
  await page.waitForTimeout(2200)

  // ---- 第二道：真机这张单 MAT-001 缺 2（报工时无本地批次），应弹「强制完工」逃生口 ----
  const forceBox = page.locator('.el-message-box:visible').first()
  if ((await forceBox.count()) > 0) {
    const boxText = flat(await forceBox.innerText().catch(() => ''))
    check('有缺口时弹「强制完工」逃生口', boxText.includes('强制完工') && boxText.includes('缺口'), boxText.slice(0, 160))
    await forceBox.locator('button', { hasText: '强制完工' }).first().click()
    await page.waitForTimeout(2500)
    const forceMsg = flat(await page.locator('.el-message').first().innerText().catch(() => ''))
    check('强制完工成功且缺口留痕', forceMsg.includes('已强制完工'), forceMsg.slice(0, 120))
  } else {
    const okMsg = flat(await page.locator('.el-message').first().innerText().catch(() => ''))
    check('完工成功提示', okMsg.includes('完工成功'), okMsg.slice(0, 120))
  }

  // ---- 列表刷新后状态变「已完工」----
  await page.waitForTimeout(800)
  const rowAfter = page.locator('.el-table__row', { hasText: TARGET_DOC }).first()
  const rowText = flat(await rowAfter.innerText())
  check('该工单状态变为已完工', rowText.includes('已完工'), rowText.slice(0, 200))

  // ---- 详情抽屉：序列号小节列出 2 个号 ----
  await rowAfter.locator('button', { hasText: '工序' }).first().click()
  await page.waitForTimeout(1200)
  const drawer = page.locator('.el-drawer:visible').first()
  const drawerText = flat(await drawer.innerText().catch(() => ''))
  check('抽屉有「序列号（2 个）」小节', drawerText.includes('序列号（2个）'), drawerText.slice(-260))
  check('抽屉里能逐个看到号', drawerText.includes('SN2026-M66-F') && drawerText.includes('SN2026-M66-G'), '')
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
} finally {
  await page.screenshot({ path: 'e2e/m66-last.png', fullPage: false }).catch(() => {})
  await browser.close()
}

const apiErrors = errors.filter(e => e.startsWith('api '))
const pageErrors = errors.filter(e => e.startsWith('pageerror'))
console.log(`\n== 通过 ${pass} / 失败 ${fail} ==`)
if (apiErrors.length) console.log('接口异常：\n' + [...new Set(apiErrors)].slice(0, 10).join('\n'))
if (pageErrors.length) console.log('前端异常：\n' + [...new Set(pageErrors)].slice(0, 10).join('\n'))
check('无接口异常', apiErrors.length === 0, `${apiErrors.length} 条`)
check('无前端异常', pageErrors.length === 0, `${pageErrors.length} 条`)
console.log(`\n== 最终 ${pass} 通过 / ${fail} 失败 ==`)
process.exit(fail > 0 ? 1 : 0)
