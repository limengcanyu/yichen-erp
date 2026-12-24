import { chromium } from 'playwright-core'

// M73 回归：存货跌价准备与可变现净值 —— yichen-erp/docs/inventory-impairment-design.md
// 真机前置数据（11 月）：IMP-E2E1 200 件 / 成本 2000 / 主数据售价 8 → 应计提 400；
//                        IMP-E2E2 50 件 / 成本 500 / 无任何取价来源 → 必须被跳过而不是按 0 计提。
// 关键断言：
//  1) 侧栏「财务管理」下有「存货跌价」入口（坑 49：侧栏真值在 Index.vue 手写数组）
//  2) 四张指标卡口径：账面成本 / NRV / 应有余额 / 本次差额，差额是唯一出凭证的数字
//  3) 取不到价的物料单独提示，不能让它悄悄按「一文不值」全额计提
//  4) 草稿可改价：NRV 单价 = 估计售价 − 三项，且改完即时重算该行与单据汇总
//  5) 重新计算会覆盖手工值（D17，前端文案与后端行为必须一致）
//  6) 记账后单据只读：改价 / 重新计算 / 记账 / 作废 全部禁用
//  7) 历史单据可查看明细（抽屉）
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const PERIOD = (() => {
  const d = new Date()
  d.setDate(1)
  d.setMonth(d.getMonth() - 1)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`
})()

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1680, height: 1300 } })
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

/** 主卡片区的四张指标卡（抽屉里也有 metric-card，必须锚定到第一张 el-card） */
const metricMap = async () => {
  const texts = await page.locator('.el-card').first().locator('.metric-card:visible').allInnerTexts()
  const m = {}
  for (const t of texts) {
    const parts = String(t).split('\n').map(s => s.trim()).filter(Boolean)
    if (parts.length >= 2) m[flat(parts[0])] = flat(parts[1])
  }
  return m
}

const rowCount = async () => page.locator('.impairment-table tbody tr.el-table__row:visible').count()
const tableText = async () => flat(await page.locator('.impairment-table').first().innerText())
const buttonByText = t => page.locator('.toolbar button', { hasText: t }).first()

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 1 侧栏入口（坑 49）
  const sidebarText = async () => flat(await page.locator('.side-menu').innerText())
  if (!(await sidebarText()).includes('存货跌价')) {
    await page.locator('.side-menu').getByText('财务管理').first().click()
    await page.waitForTimeout(800)
  }
  check('侧栏有「存货跌价」入口', (await sidebarText()).includes('存货跌价'),
    (await sidebarText()).slice(0, 200))
  await page.locator('.side-menu').getByText('存货跌价').first().click()
  await page.waitForURL(u => u.pathname.includes('/finance/impairment'), { timeout: 15000 })
  await page.waitForFunction(() => document.querySelectorAll('.metric-card').length >= 4, { timeout: 30000 })
  await page.waitForTimeout(600)
  check('跳转到存货跌价页', page.url().includes('/finance/impairment'), page.url())

  // ---------------------------------------------- 2 期间与四张卡
  const periodText = flat(await page.locator('.toolbar input').first().inputValue())
  check(`默认期间是上月（${PERIOD}）`, periodText.includes(PERIOD), periodText)

  const metrics = await metricMap()
  check('四张指标卡齐全',
    ['期末账面成本', '可变现净值', '应有余额', '本次差额'].every(k => k in metrics), JSON.stringify(metrics))
  check('期末账面成本 2,000.00', metrics['期末账面成本'] === '2,000.00', metrics['期末账面成本'])
  check('可变现净值 1,600.00', metrics['可变现净值'] === '1,600.00', metrics['可变现净值'])
  check('应有余额 400.00', metrics['应有余额'] === '400.00', metrics['应有余额'])
  check('本次差额 400.00', metrics['本次差额'] === '400.00', metrics['本次差额'])

  // ---------------------------------------------- 3 取不到价的物料必须被点名
  const alerts = flat(await page.locator('.el-card').first().innerText())
  check('提示「1 个物料取不到估计售价」', alerts.includes('1个物料取不到估计售价'), alerts.slice(0, 240))
  check('跳过清单点名 IMP-E2E2', alerts.includes('IMP-E2E2'), alerts.slice(0, 300))

  // ---------------------------------------------- 4 明细行
  const headers = flat(await page.locator('.impairment-table .el-table__header-wrapper').first().innerText())
  const COLUMNS = ['物料', '结存量', '账面成本', '单位成本', '估计售价', '取价来源', 'NRV单价', 'NRV总额', '应计提', '操作']
  check('明细 10 列齐全', COLUMNS.every(c => headers.includes(c)), headers)
  check('明细只有 1 行（差价的物料不进表）', (await rowCount()) === 1, String(await rowCount()))
  const rowText = await tableText()
  check('明细行是 IMP-E2E1', rowText.includes('IMP-E2E1'), rowText.slice(0, 240))
  check('取价来源显示「主数据」', rowText.includes('主数据'), rowText.slice(0, 240))
  check('应计提 400.00', rowText.includes('400.00'), rowText.slice(0, 240))
  check('状态是草稿', flat(await page.locator('.toolbar').innerText()).includes('草稿'))
  await page.screenshot({ path: 'e2e/m73-01-overview.png' })

  // ---------------------------------------------- 5 改价：售价 5 / 费用 0.5 / 税费 0.5 → NRV 4
  await page.locator('.impairment-table button', { hasText: '改价' }).first().click()
  await page.waitForSelector('.el-dialog:visible', { timeout: 8000 })
  const inputOf = label => page.locator('.el-dialog .el-form-item', { hasText: label }).first().locator('input')
  await inputOf('估计售价').fill('5')
  await inputOf('单位销售费用').fill('0.5')
  await inputOf('单位相关税费').fill('0.5')
  await page.waitForTimeout(300)
  const dialogText = flat(await page.locator('.el-dialog:visible').innerText())
  check('弹窗实时预览 NRV 单价 4.0000', dialogText.includes('4.0000'), dialogText.slice(0, 300))
  check('弹窗实时预览应计提 1,200.00', dialogText.includes('1,200.00'), dialogText.slice(0, 300))
  await page.screenshot({ path: 'e2e/m73-02-edit-dialog.png' })
  await page.locator('.el-dialog:visible button', { hasText: '保存并重算' }).first().click()
  await page.waitForTimeout(1800)
  const afterEdit = await tableText()
  check('保存后取价来源变「手工」', afterEdit.includes('手工'), afterEdit.slice(0, 240))
  check('保存后应计提 1,200.00', afterEdit.includes('1,200.00'), afterEdit.slice(0, 240))
  const afterEditMetrics = await metricMap()
  check('单据汇总同步：本次差额 1,200.00', afterEditMetrics['本次差额'] === '1,200.00',
    JSON.stringify(afterEditMetrics))
  await page.screenshot({ path: 'e2e/m73-03-manual-price.png' })

  // ---------------------------------------------- 6 重新计算覆盖手工值（D17）
  await buttonByText('重新计算').click()
  await page.waitForTimeout(2000)
  const afterRegen = await tableText()
  check('重新计算后来源回「主数据」', afterRegen.includes('主数据'), afterRegen.slice(0, 240))
  check('重新计算后覆盖手工值 → 应计提 400.00', !afterRegen.includes('1,200.00'), afterRegen.slice(0, 300))

  // ---------------------------------------------- 7 记账
  await buttonByText('记账').click()
  await page.waitForSelector('.el-message-box:visible', { timeout: 8000 })
  const confirmText = flat(await page.locator('.el-message-box:visible').innerText())
  check('记账前有差额确认提示', confirmText.includes('差额'), confirmText.slice(0, 200))
  await page.locator('.el-message-box:visible button', { hasText: '确定' }).first().click()
  await page.waitForTimeout(2200)
  const toolbar = flat(await page.locator('.toolbar').innerText())
  check('状态变「已记账」', toolbar.includes('已记账'), toolbar)
  check('显示凭证号 PZ', toolbar.includes('凭证PZ'), toolbar)
  const disabled = async t => page.locator('.toolbar button', { hasText: t }).first().isDisabled()
  check('已记账后「记账」禁用', await disabled('记账'))
  check('已记账后「重新计算」禁用', await disabled('重新计算'))
  check('已记账后「作废」禁用', await disabled('作废'))
  check('已记账后「改价」禁用',
    await page.locator('.impairment-table button', { hasText: '改价' }).first().isDisabled())
  await page.screenshot({ path: 'e2e/m73-04-posted.png' })

  // ---------------------------------------------- 8 历史单据 + 抽屉
  const histText = flat(await page.locator('.el-card').nth(1).innerText())
  check('历史单据表出现本期单号', /IP\d{11}/.test(histText), histText.slice(0, 240))
  check('历史单据状态「已记账」', histText.includes('已记账'), histText.slice(0, 240))
  await page.locator('.el-card').nth(1).locator('button', { hasText: '查看' }).first().click()
  await page.waitForSelector('.el-drawer:visible', { timeout: 8000 })
  await page.waitForTimeout(900)
  const drawerText = flat(await page.locator('.el-drawer:visible').innerText())
  check('抽屉显示计提明细', drawerText.includes('IMP-E2E1') && drawerText.includes('400.00'),
    drawerText.slice(0, 300))
  await page.screenshot({ path: 'e2e/m73-05-history-drawer.png' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
  await page.screenshot({ path: 'e2e/m73-99-error.png' }).catch(() => {})
} finally {
  check('无前端异常 / 接口非 0', errors.length === 0, errors.slice(0, 3).join(' | '))
  console.log(`\n=== M73 回归：${pass} OK / ${fail} FAIL ===`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
