import { chromium } from 'playwright-core'

// M85 回归：催收记录与承诺还款 —— yichen-erp/docs/collection-log-design.md
//
// 真机基线（2026-12-25 造数，TODAY = 2026-12-25）：
//   YS20261225-002（华东贸易 66，到期 12-21）已有 2 条催收，最新一条承诺 12-27 付 30 → 台账「剩 2 天」
//   YS20261225-004（CUS-E2E 20）承诺 12-22 付 20，收款已作废 → 「已违约 · 超 3 天」
//   待跟进：违约 1 / 7 天内到期 1 / 从未催收 3 / 合计 5
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
page.on('pageerror', e => errors.push('pageerror: ' + (e?.stack || e?.message || JSON.stringify(e)) + ' @ ' + page.url()))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      // 负向用例（承诺超额等）不在这里触发，任何 code≠0 都算问题
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const tableRows = () => page.locator('.el-table__body-wrapper tr')
/** 催收抽屉：页面上还挂着「核销记录」抽屉，必须按独有内容定位，不能取 .first() */
const collectDrawer = () => page.locator('.el-drawer').filter({ hasText: '承诺付款日' }).first()
const headers = async () => flat(await page.locator('.el-table__header-wrapper').first().innerText())

/** 页面上会同时挂多个 el-select 下拉（坑 33），只点可见的那个 */
async function pickFromSelect(selectLocator, text) {
  await selectLocator.click()
  await page.waitForTimeout(350)
  const dd = page.locator('.el-select-dropdown')
  const n = await dd.count()
  for (let i = 0; i < n; i++) {
    const box = await dd.nth(i).boundingBox()
    if (!box || box.height < 10) continue
    const item = dd.nth(i).locator('.el-select-dropdown__item').filter({ hasText: text }).first()
    if (await item.count()) { await item.click(); return true }
  }
  return false
}

/** 找到某单号所在行的行 locator */
const rowOf = docNo => tableRows().filter({ hasText: docNo }).first()

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ---------------------------------------------- 1. 台账：催收列与待跟进按钮
  await page.goto(BASE + '/finance/receivables', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  const h = await headers()
  check('台账表头有「催收」列', h.includes('催收'), h.slice(0, 120))
  check('台账表头仍有「业务员」列（M84 未回退）', h.includes('业务员'))

  const followBtn = page.locator('button:visible').filter({ hasText: '待跟进' }).first()
  check('工具栏有「待跟进」按钮', await followBtn.count() === 1)
  const badge = await page.locator('.follow-badge').first().innerText().catch(() => '')
  check('待跟进按钮带条数', Number(flat(badge)) >= 1, badge)

  const rowA = rowOf('YS20261225-002')
  const rowAText = flat(await rowA.innerText())
  check('A 单催收列显示「剩 2 天」', rowAText.includes('剩2天'), rowAText.slice(0, 160))
  const rowB = rowOf('YS20261225-004')
  const rowBText = flat(await rowB.innerText())
  check('B 单催收列显示「超 3 天」', rowBText.includes('超3天'), rowBText.slice(0, 160))
  await page.screenshot({ path: 'e2e/m85-01-receivable.png' })

  // ---------------------------------------------- 2. 催收抽屉：抬头 + 承诺摘要 + 历史
  await rowA.locator('button', { hasText: '催收' }).click()
  await page.waitForTimeout(900)
  const drawer = collectDrawer()
  check('催收抽屉打开', await drawer.isVisible())
  const dText = flat(await drawer.innerText())
  check('抽屉抬头显示未结 ¥66.00', dText.includes('未结：¥66.00'), dText.slice(0, 120))
  check('承诺摘要条显示「待兑现 · 剩 2 天」', dText.includes('待兑现·剩2天'))
  check('承诺摘要条显示承诺日 2026-12-27 与金额 30.00', dText.includes('2026-12-27') && dText.includes('30.00'))
  const histRows = await drawer.locator('.el-table__body-wrapper tr').count()
  check('历史 2 条', histRows === 2, histRows)
  check('历史表头 9 列', flat(await drawer.locator('.el-table__header-wrapper').innerText()).includes('承诺状态'))
  // 有承诺的那行不给「删」，无承诺的那行给
  const promiseRow = drawer.locator('.el-table__body-wrapper tr').filter({ hasText: '30.00' }).first()
  check('有承诺的那行没有「删」按钮',
    await promiseRow.locator('button', { hasText: '删' }).count() === 0)
  check('无承诺的那行有「删」按钮',
    await drawer.locator('button', { hasText: '删' }).count() === 1)
  await page.screenshot({ path: 'e2e/m85-02-collect-drawer.png' })

  // ---------------------------------------------- 3. 新增一条无承诺催收
  await pickFromSelect(drawer.locator('.el-select').first(), '邮件')
  await drawer.locator('textarea').first().fill('M85 回归：邮件提醒一次')
  await drawer.locator('button', { hasText: '保存催收记录' }).click()
  await page.waitForTimeout(1500)
  const msg1 = await page.locator('.el-message--success').first().innerText().catch(() => '')
  check('保存成功提示', msg1.includes('催收记录已保存'), msg1)
  const histRows2 = await drawer.locator('.el-table__body-wrapper tr').count()
  check('历史变 3 条', histRows2 === 3, histRows2)
  check('新增后有两行无承诺可删（原 1 + 新增 1）',
    await drawer.locator('button', { hasText: '删' }).count() === 2)

  // ---------------------------------------------- 4. 改描述字段
  await drawer.locator('.el-table__body-wrapper tr').first().locator('button', { hasText: '改' }).click()
  await page.waitForTimeout(600)
  const editDlg = page.locator('.el-dialog:visible').filter({ hasText: '修改催收记录' }).first()
  check('修改弹窗打开', await editDlg.isVisible())
  await editDlg.locator('textarea').first().fill('M85 回归：改过的沟通内容')
  await editDlg.locator('button', { hasText: '保存' }).click()
  await page.waitForTimeout(1200)
  const dText2 = flat(await drawer.innerText())
  check('修改生效', dText2.includes('M85回归：改过的沟通内容'), dText2.slice(0, 200))
  await page.screenshot({ path: 'e2e/m85-03-edit-dialog.png' })

  // ---------------------------------------------- 5. 删掉无承诺那条
  await drawer.locator('.el-table__body-wrapper tr').first().locator('button', { hasText: '删' }).click()
  await page.waitForTimeout(500)
  const box = page.locator('.el-message-box').first()
  check('删除前有二次确认', await box.isVisible())
  await box.locator('button', { hasText: '删除' }).click()
  await page.waitForTimeout(1300)
  const histRows3 = await drawer.locator('.el-table__body-wrapper tr').count()
  check('删除后历史回到 2 条', histRows3 === 2, histRows3)
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 6. 待跟进清单
  await followBtn.click()
  await page.waitForTimeout(1200)
  const followDlg = page.locator('.el-dialog:visible').filter({ hasText: '待跟进' }).first()
  check('待跟进弹窗打开', await followDlg.isVisible())
  const fText = flat(await followDlg.innerText())
  check('三类计数齐（违约 1 / 到期 1 / 从未催收 3）',
    fText.includes('违约1') && fText.includes('7天内到期1') && fText.includes('从未催收3'), fText.slice(0, 160))
  const fRows = await followDlg.locator('.el-table__body-wrapper tr').count()
  check('清单 5 行', fRows === 5, fRows)
  const firstRow = flat(await followDlg.locator('.el-table__body-wrapper tr').first().innerText())
  check('首行是「已违约」且为 B 单', firstRow.includes('已违约') && firstRow.includes('YS20261225-004'), firstRow.slice(0, 120))
  check('首行承诺逾期 3 天、未结 20.00', firstRow.includes('20.00') && firstRow.includes('2026-12-22'))
  await page.screenshot({ path: 'e2e/m85-04-follow-up.png' })

  // 去催收：跳到该单抽屉，抬头未结要用清单值兜底（该行可能不在当前页）
  await followDlg.locator('.el-table__body-wrapper tr').first().locator('button', { hasText: '去催收' }).click()
  await page.waitForTimeout(1200)
  check('去催收后清单关闭', !(await followDlg.isVisible()))
  const dText3 = flat(await collectDrawer().innerText())
  check('抽屉切到 B 单（单号 + 未结 ¥20.00）', dText3.includes('YS20261225-004') && dText3.includes('未结：¥20.00'), dText3.slice(0, 120))
  check('B 单抽屉摘要条为「已违约 · 超 3 天」', dText3.includes('已违约·超3天'))
  await page.screenshot({ path: 'e2e/m85-05-cross-doc.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(400)

  // ---------------------------------------------- 7. 承诺超额被前端拦下（不发请求）
  await rowA.locator('button', { hasText: '催收' }).click()
  await page.waitForTimeout(900)
  const dr2 = collectDrawer()
  const pickerInputs = dr2.locator('.el-date-editor input')
  await pickerInputs.nth(1).fill('2026-12-28')
  await pickerInputs.nth(1).press('Enter')
  await dr2.locator('input[type="number"], .el-input-number input').first().fill('99')
  await dr2.locator('button', { hasText: '保存催收记录' }).click()
  await page.waitForTimeout(700)
  const before = errors.length
  const errMsg = await page.locator('.el-message--error').first().innerText().catch(() => '')
  check('承诺超额被拒（提示未结金额）', errMsg.includes('未结金额') || errors.length > before, errMsg)
  // 这一条 10001 是预期内的负向用例，不算页面错误
  for (let i = errors.length - 1; i >= 0; i--) {
    if (errors[i].includes('承诺金额不能超过')) errors.splice(i, 1)
  }
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 →', e.message)
} finally {
  console.log(`\n==== ${pass} OK / ${fail} FAIL ====`)
  if (errors.length) {
    console.log('--- 页面/接口错误 ---')
    errors.slice(0, 12).forEach(x => console.log('  ' + x))
  }
  await browser.close()
  process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
}
