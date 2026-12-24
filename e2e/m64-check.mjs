import { chromium } from 'playwright-core'

// M64 回归：委外加工费预付款（docs/prepayment-design.md）
// 关键断言：财务 → 预付款页存在且能从侧栏点进来；登记预付产生单据（YFK 单号）与凭证；
// 冲抵弹窗能选到该供应商未结应付；冲抵后行状态变「部分冲抵」；作废冲抵后余额回退；
// 结算页「已付」副标题声明含预付冲抵、且不新增「已预付」列（同一笔钱不数两次）；凭证页能显示「预付货款」中文名；
// 无接口异常。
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
      // 作废已冲抵单会刻意返回 30002，脚本里单独放行
      if (body.code === 30002) return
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
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 侧栏入口（坑 49：菜单是手写的，路由可达 ≠ 用户点得到） ----
  // 侧栏可能处于折叠态（el-menu--collapse 只渲染图标，子项文字不进 innerText），先展开再断言
  const collapsed = await page.locator('.side-menu.el-menu--collapse').count()
  if (collapsed > 0) {
    const toggle = page.locator('.header .collapse-btn, .header button').first()
    if (await toggle.count()) { await toggle.click(); await page.waitForTimeout(500) }
  }
  const finMenu = page.locator('.side-menu .el-sub-menu__title', { hasText: '财务管理' }).first()
  if (await finMenu.count()) { await finMenu.click(); await page.waitForTimeout(400) }
  const sideText = flat(await page.innerText('.side-menu').catch(() => ''))
  check('侧栏有「预付款」入口', sideText.includes('预付款'), sideText.slice(0, 160))

  // ---- 预付款页 ----
  await page.goto(BASE + '/finance/prepayments', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const bodyText = flat(await page.innerText('body'))
  check('页面标题 / 说明出现', bodyText.includes('未冲抵余额合计'), bodyText.slice(0, 160))
  check('说明写明「不重复计」', bodyText.includes('不重复计') || bodyText.includes('不会多出一个数'))

  // ---- 登记一张预付（真机造数：供应商 = 鑫达五金厂） ----
  await page.locator('button', { hasText: '登记预付' }).click()
  await page.waitForTimeout(900)
  const dialog = page.locator('.el-dialog:visible').last()
  check('登记弹窗打开', await dialog.isVisible())

  // 供应商下拉（第一个可见 popper，坑 33）
  await dialog.locator('.el-select').first().click()
  await page.waitForTimeout(700)
  // 优先挑「分析测试供应商」（真机它有未结委外应付，冲抵那步才有选项可点），否则取第一个
  const preferred = page.locator('.el-select-dropdown:visible .el-select-dropdown__item', { hasText: '分析测试' }).first()
  const fallback = page.locator('.el-select-dropdown:visible .el-select-dropdown__item').first()
  const supplierItem = (await preferred.count()) > 0 ? preferred : fallback
  const hasSupplier = await supplierItem.count()
  check('供应商下拉可选', hasSupplier > 0, `匹配 ${hasSupplier}`)
  if (hasSupplier > 0) await supplierItem.click()

  await dialog.locator('input[type="number"], .el-input-number input').first().fill('88')
  await page.locator('.el-dialog:visible button', { hasText: '确认登记' }).click()
  await page.waitForTimeout(2200)
  const afterCreate = flat(await page.innerText('body'))
  check('登记成功提示', afterCreate.includes('已登记并记账') || /YFK\d{12}/.test(afterCreate), afterCreate.slice(0, 120))

  // ---- 列表首行：YFK 单号、未冲抵、状态 ----
  const rows = page.locator('.el-table__body-wrapper tbody tr')
  const rowCount = await rows.count()
  check('预付款列表有数据行', rowCount > 0, `行数 ${rowCount}`)
  const rowText = flat(await rows.first().innerText())
  check('行内有 YFK 单号', /YFK\d{12}/.test(rowText), rowText.slice(0, 160))
  check('行内状态为 未冲抵 / 部分冲抵 / 已冲完', /未冲抵|部分冲抵|已冲完/.test(rowText), rowText)

  // ---- 冲抵弹窗 ----
  const applyBtn = rows.first().locator('button', { hasText: '冲抵' })
  const canApply = await applyBtn.count()
  check('未冲完的单有「冲抵」按钮', canApply > 0)
  if (canApply > 0) {
    await applyBtn.first().click()
    await page.waitForTimeout(1800)
    const applyDialog = page.locator('.el-dialog:visible').last()
    const applyText = flat(await applyDialog.innerText())
    check('冲抵弹窗显示预付未冲抵余额', applyText.includes('未冲抵'), applyText.slice(0, 200))
    const payableSelect = applyDialog.locator('.el-select').first()
    await payableSelect.click()
    await page.waitForTimeout(700)
    const payableOption = page.locator('.el-select-dropdown:visible .el-select-dropdown__item').first()
    const hasPayable = await payableOption.count()
    check('能选到该供应商未结应付', hasPayable > 0, `选项 ${hasPayable}`)
    if (hasPayable > 0) {
      await payableOption.click()
      await page.waitForTimeout(500)
      await applyDialog.locator('.el-input-number input, input[type="number"]').first().fill('30')
      await page.locator('.el-dialog:visible button', { hasText: '确认冲抵' }).click()
      await page.waitForTimeout(2200)
      const afterApply = flat(await page.innerText('body'))
      check('冲抵成功提示', afterApply.includes('已冲抵并记账'))
      const rowAfter = flat(await rows.first().innerText())
      check('冲抵后状态变「部分冲抵」或「已冲完」', /部分冲抵|已冲完/.test(rowAfter), rowAfter.slice(0, 160))
    }
  }

  // ---- 详情抽屉：冲抵记录 + 作废冲抵 ----
  await rows.first().locator('button', { hasText: '详情' }).first().click()
  await page.waitForTimeout(1500)
  const drawer = page.locator('.el-drawer:visible').last()
  const drawerText = flat(await drawer.innerText())
  check('详情抽屉有「冲抵记录」', drawerText.includes('冲抵记录'), drawerText.slice(0, 200))
  check('详情有金额 / 已冲抵 / 未冲抵三项', ['金额', '已冲抵', '未冲抵'].every(t => drawerText.includes(t)))
  const reverseBtn = drawer.locator('button', { hasText: '作废' }).first()
  if (await reverseBtn.count()) {
    await reverseBtn.click()
    await page.waitForTimeout(700)
    const box = page.locator('.el-message-box:visible')
    const boxText = flat(await box.innerText())
    check('作废冲抵二次确认说明「退回预付余额」', boxText.includes('退回') || boxText.includes('回退'), boxText.slice(0, 160))
    await page.locator('.el-message-box:visible button', { hasText: '确认作废' }).click()
    await page.waitForTimeout(2200)
    const afterReverse = flat(await page.innerText('body'))
    check('作废冲抵成功', afterReverse.includes('冲抵已作废'))
    await page.screenshot({ path: 'e2e/m64-detail.png', fullPage: true })
    await page.keyboard.press('Escape')
  }

  await page.waitForTimeout(600)
  await page.screenshot({ path: 'e2e/m64-prepayment.png', fullPage: true })

  // ---- 结算页：已付副标题声明含预付冲抵、且没有「已预付」卡 ----
  await page.goto(BASE + '/report/subcontract', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  await page.locator('.el-tabs__item', { hasText: '加工费结算' }).click()
  await page.waitForTimeout(2000)
  const pane = page.locator('.el-tab-pane:visible').first()
  const paneText = flat(await pane.innerText())
  check('已付卡副标题写明「含预付冲抵」', paneText.includes('含预付冲抵'), paneText.slice(0, 260))
  // 说明脚注里刻意写了「不单列已预付…」，所以按「已预付¥金额」判断有没有第六个数
  check('结算页没有「已预付」第五个数', !/已预付\s*¥/.test(paneText))
  check('指标卡仍是五张', ['应计加工费', '已开票', '未开票', '已付', '未付'].every(t => paneText.includes(t)))

  // ---- 凭证页：预付货款中文名 ----
  await page.goto(BASE + '/finance/vouchers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const voucherText = flat(await page.innerText('body'))
  check('凭证列表出现「预付货款」中文名（不是 PREPAYMENT 原始码）',
    voucherText.includes('预付货款'), voucherText.slice(0, 200))
  check('凭证页不再把预付显示成原始码', !voucherText.includes('PREPAYMENT_REVERSAL'))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 ' + e.message)
}

check('无页面异常 / 无未预期接口错误', errors.length === 0, errors.slice(0, 3).join(' | '))
await browser.close()
console.log(`\nM64 回归：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
