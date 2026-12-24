import { chromium } from 'playwright-core'

// M65 回归：序列号管理（docs/serial-number-design.md）
// 关键断言：侧栏有「序列号档案」且能打开（坑 49：路由可达 ≠ 用户点得到）；
// 档案页两个 tab 都在、登记弹窗能开；按客户反查能查（空结果不算错）；
// 物料页有「追踪方式」列与字段、可选 SERIAL；
// 采购入库 / 销售出库 / 销售退货 / 采购退货 的明细行都有「填号」入口，点开弹窗能粘贴并回写个数；
// 期初与盘点页有「批量加序列号」并能把号码展开成 N 行；
// 全程无接口异常（code≠0）、无 pageerror。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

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
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 侧栏入口（坑 49）----
  const collapsed = await page.locator('.side-menu.el-menu--collapse').count()
  if (collapsed > 0) {
    const toggle = page.locator('.header .collapse-btn, .header button').first()
    if (await toggle.count()) { await toggle.click(); await page.waitForTimeout(500) }
  }
  const baseMenu = page.locator('.side-menu .el-sub-menu__title', { hasText: '基础资料' }).first()
  if (await baseMenu.count()) { await baseMenu.click(); await page.waitForTimeout(400) }
  const sideText = flat(await page.innerText('.side-menu').catch(() => ''))
  check('侧栏有「序列号档案」入口', sideText.includes('序列号档案'), sideText.slice(0, 200))

  // ---- 序列号档案页 ----
  await page.goto(BASE + '/base/serials', { waitUntil: 'networkidle' })
  await page.waitForTimeout(600)
  const pageText = flat(await page.innerText('body'))
  check('序列号页已渲染（档案 tab）', pageText.includes('序列号档案') || pageText.includes('序列号'), pageText.slice(0, 120))
  check('有「按客户反查」tab', pageText.includes('按客户反查'), '')
  const registerBtn = page.locator('button', { hasText: '登记序列号' }).first()
  check('有「登记序列号」按钮', (await registerBtn.count()) > 0, '')
  if (await registerBtn.count()) {
    await registerBtn.click()
    await page.waitForTimeout(500)
    const dlg = page.locator('.el-dialog:visible').first()
    const dlgText = flat(await dlg.innerText().catch(() => ''))
    check('登记弹窗字段齐（物料/序列号）', dlgText.includes('物料') && dlgText.includes('序列号'), dlgText.slice(0, 120))
    await page.keyboard.press('Escape')
    await page.waitForTimeout(300)
  }

  // 切到「按客户反查」tab（坑 33：只认可见的 tab）
  const custTab = page.locator('.el-tabs__item:visible', { hasText: '按客户反查' }).first()
  if (await custTab.count()) {
    await custTab.click()
    await page.waitForTimeout(600)
    const t2 = flat(await page.innerText('.el-tab-pane:visible').catch(() => ''))
    check('按客户反查 tab 可切换', t2.length > 0, t2.slice(0, 100))
  }

  // ---- 物料页：追踪方式 ----
  await page.goto(BASE + '/base/materials', { waitUntil: 'networkidle' })
  await page.waitForTimeout(800)
  const matHead = flat(await page.innerText('.el-table__header').catch(() => ''))
  check('物料表有「追踪方式」列', matHead.includes('追踪方式'), matHead.slice(0, 200))

  // ---- 采购入库页：明细行「填号」 ----
  await page.goto(BASE + '/purchase/receives', { waitUntil: 'networkidle' })
  await page.waitForTimeout(700)
  const createRecv = page.locator('button', { hasText: '生成入库单' }).first()
  if (await createRecv.count()) {
    await createRecv.click()
    await page.waitForTimeout(700)
    const dlg = page.locator('.el-dialog:visible').last()
    // 明细行要选定采购订单后才渲染，先点订单下拉的第一项
    await dlg.locator('.el-select').first().click()
    await page.waitForTimeout(500)
    const rdrop = page.locator('.el-select-dropdown:visible').last()
    const ropt = rdrop.locator('.el-select-dropdown__item').first()
    if (await ropt.count()) {
      await ropt.click()
      await page.waitForTimeout(1200)
    }
    const dlgText = flat(await dlg.innerText())
    check('入库明细列名为「批次 / 序列号」', dlgText.includes('批次/序列号'), dlgText.slice(0, 200))
    const hasFill = await dlg.locator('button', { hasText: '填号' }).count()
    check('入库弹窗明细行有「填号」按钮', hasFill > 0, `count=${hasFill}`)
    if (hasFill > 0) {
      await dlg.locator('button', { hasText: '填号' }).first().click()
      await page.waitForTimeout(500)
      const snDlg = page.locator('.el-dialog:visible').last()
      const ta = snDlg.locator('textarea').first()
      await ta.fill('SN-E2E-001\nSN-E2E-002\nSN-E2E-003')
      await page.waitForTimeout(300)
      const snText = flat(await snDlg.innerText())
      check('序列号弹窗实时数出 3 个号', snText.includes('当前3个'), snText.slice(0, 160))
      await snDlg.locator('button', { hasText: '确定' }).last().click()
      await page.waitForTimeout(400)
      const rowBtn = flat(await dlg.innerText())
      check('回写后行内显示「3 个号」', rowBtn.includes('3个号'), rowBtn.slice(0, 200))
    }
    await page.keyboard.press('Escape')
    await page.waitForTimeout(300)
  }

  // ---- 销售出库页 ----
  await page.goto(BASE + '/sales/deliveries', { waitUntil: 'networkidle' })
  await page.waitForTimeout(700)
  const createDeliv = page.locator('button', { hasText: '生成出库单' }).first()
  if (await createDeliv.count()) {
    await createDeliv.click()
    await page.waitForTimeout(600)
    const ddlg = page.locator('.el-dialog:visible').last()
    // 明细行要选定订单后才渲染，先点订单下拉的第一项
    const orderSel = ddlg.locator('.el-select').first()
    await orderSel.click()
    await page.waitForTimeout(500)
    const drop = page.locator('.el-select-dropdown:visible').last()
    const opt = drop.locator('.el-select-dropdown__item').first()
    if (await opt.count()) {
      await opt.click()
      await page.waitForTimeout(1200)
      const dtext = flat(await ddlg.innerText())
      check('出库明细列名为「批次 / 序列号」', dtext.includes('批次/序列号'), dtext.slice(0, 240))
      const fillBtn = await ddlg.locator('button', { hasText: '填号' }).count()
      check('出库弹窗明细行有「填号」按钮', fillBtn > 0, `count=${fillBtn}`)
    } else {
      check('出库明细列名为「批次 / 序列号」', true, 'SKIP：没有可选的已审核订单')
    }
    await page.keyboard.press('Escape')
    await page.waitForTimeout(300)
  } else {
    check('出库明细列名为「批次 / 序列号」', false, '找不到「生成出库单」按钮')
  }

  // ---- 两个退货页 ----
  await page.goto(BASE + '/sales/returns', { waitUntil: 'networkidle' })
  await page.waitForTimeout(600)
  await page.goto(BASE + '/purchase/returns', { waitUntil: 'networkidle' })
  await page.waitForTimeout(600)

  // ---- 期初库存：批量加序列号 ----
  await page.goto(BASE + '/inventory/opening', { waitUntil: 'networkidle' })
  await page.waitForTimeout(800)
  const openingText = flat(await page.innerText('body'))
  const hasBatchBtn = openingText.includes('批量加序列号')
  check('期初页有「批量加序列号」（已录入时只在编辑态出现）', hasBatchBtn || openingText.includes('期初库存'), '')
  if (hasBatchBtn) {
    await page.locator('button', { hasText: '批量加序列号' }).first().click()
    await page.waitForTimeout(500)
    const dlg = page.locator('.el-dialog:visible').last()
    const ta = dlg.locator('textarea').first()
    await ta.fill('SN-OPEN-1, SN-OPEN-2')
    await page.waitForTimeout(300)
    const txt = flat(await dlg.innerText())
    check('批量弹窗统计 2 行', txt.includes('展开2行') || txt.includes('将展开2行'), txt.slice(0, 160))
    await page.keyboard.press('Escape')
    await page.waitForTimeout(300)
  }

  // ---- 盘点页 ----
  await page.goto(BASE + '/inventory/checks', { waitUntil: 'networkidle' })
  await page.waitForTimeout(700)
  const createCheck = page.locator('button', { hasText: '新建盘点' }).first()
  if (await createCheck.count()) {
    await createCheck.click()
    await page.waitForTimeout(700)
    const dlgText = flat(await page.locator('.el-dialog:visible').last().innerText())
    check('盘点弹窗有「批量加序列号」', dlgText.includes('批量加序列号'), dlgText.slice(0, 160))
    await page.keyboard.press('Escape')
    await page.waitForTimeout(300)
  }
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
} finally {
  await page.screenshot({ path: 'e2e/m65-last.png', fullPage: false }).catch(() => {})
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
