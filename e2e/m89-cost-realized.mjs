import { chromium } from 'playwright-core'

// M89 回归：已实现成本差异的流水口径（COST_REALIZED + FIN_ONLY 四桶）
// 设计：yichen-erp/docs/cost-realized-flow-design.md §10.3
//
// 真机基线（2026-12-26，V84 迁移后）：
//   33 条「已发完批次重估」流水从 COST_ADJ 迁到 COST_REALIZED，合计 752.1369
//   回放 74,852.4841 / 台账 74,852.4817（差 0.0024，容差内）
//   自检页：已记账 74,852.4841 / 只进损益 752.1369 / 应记未记 0
// 本脚本只管页面结构与文案（干净库的正确性由 TransScopeTest 13 例 + CostRealizedFlowTest 13 例守住）。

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
const num = s => Number(flat(s).replace(/[^\d.-]/g, ''))

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

// 抽屉里有多张表（类型 / 按单据），所有定位必须限定在抽屉内且取第一张
const drawer = () => page.locator('.el-drawer').filter({ hasText: '记账范围自检' }).first()
const cards = () => drawer().locator('.metrics').first().locator('.el-card')
const scopeTable = () => drawer().locator('.el-table').first()
const scopeRows = () => scopeTable().locator('.el-table__body-wrapper tbody tr')

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ---------------------------------------------- 1. 打开自检抽屉
  lastStep = 'open-scope'
  await page.goto(BASE + '/report/inventory-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  await page.locator('button').filter({ hasText: '记账范围自检' }).first().click()
  await page.waitForTimeout(2500)

  check('自检抽屉打开', (await drawer().count()) === 1)
  check('四张合计卡片都在（M89 第四桶）', (await cards().count()) === 4, String(await cards().count()))

  const cardTexts = (await cards().allInnerTexts()).map(flat)
  check('卡片1 已记账 / 不记账', cardTexts[0].includes('已记账/不记账'), cardTexts[0].slice(0, 40))
  check('卡片2 是「只进损益（不动存货）」', cardTexts[1].includes('只进损益'), cardTexts[1].slice(0, 40))
  check('卡片2 说明写清「不计入漏账」', cardTexts[1].includes('不计入漏账'), cardTexts[1].slice(0, 60))
  check('卡片3 是应记未记', cardTexts[2].includes('应记未记'), cardTexts[2].slice(0, 40))
  check('卡片4 是中性净额', cardTexts[3].includes('中性净额'), cardTexts[3].slice(0, 40))

  const finOnlyAmt = num(await cards().nth(1).locator('.value').innerText())
  check('「只进损益」显示真实金额（不是 0）', finOnlyAmt > 0, String(finOnlyAmt))
  const unbookedAmt = num(await cards().nth(2).locator('.value').innerText())
  check('「应记未记」为 0：只进损益没有被算成漏账', unbookedAmt === 0, String(unbookedAmt))
  await page.screenshot({ path: 'e2e/m89-01-scope-cards.png' })

  // ---------------------------------------------- 2. 表格里的两类流水
  lastStep = 'rows'
  const tableText = flat(await scopeTable().innerText())
  check('表格出现 COST_REALIZED 类型码', tableText.includes('COST_REALIZED'), tableText.slice(0, 160))
  check('出现中文名「成本差异结转」', tableText.includes('成本差异结转'))
  check('出现「只进损益」口径标签', tableText.includes('只进损益'))
  check('COST_ADJ 仍显示「已记账」', tableText.includes('COST_ADJ') && tableText.includes('已记账'))
  check('未登记类型提示不出现（unknownTypes 为空）',
    !(await drawer().locator('.el-alert').first().isVisible().catch(() => false))
    || !flat(await drawer().locator('.el-alert').first().innerText()).includes('没登记记账口径'))

  const row = scopeRows().filter({ hasText: 'COST_REALIZED' }).first()
  check('COST_REALIZED 行存在', (await row.count()) === 1)
  const rowText = flat(await row.innerText())
  check('该行口径是「只进损益」', rowText.includes('只进损益'), rowText.slice(0, 80))
  // td 顺序：类型码 / 名称 / 口径 / 笔数 / 数量 / 带符号金额（笔数与数量都含 33，必须按列取值）
  const rowCells = await row.locator('td').allInnerTexts()
  check('该行笔数 = 33（V84 迁移的历史 33 条）', num(rowCells[3]) === 33, `笔数 ${rowCells[3]} / 数量 ${rowCells[4]}`)
  check('该行数量 = 0（重估不改数量）', num(rowCells[4]) === 0, rowCells[4])
  await page.screenshot({ path: 'e2e/m89-02-scope-rows.png' })

  // ---------------------------------------------- 3. 说明文案
  const noteText = flat(await drawer().locator('.note').first().innerText())
  check('说明写清「口径四分」', noteText.includes('口径四分'), noteText.slice(0, 80))
  check('说明写清「有凭证但不动存货」',
    noteText.includes('不动存货') && noteText.includes('已发完批次'), noteText.slice(0, 200))
  await page.screenshot({ path: 'e2e/m89-03-scope-note.png' })

  // ---------------------------------------------- 4. 成本明细账：该行金额记 0、结存不受影响
  lastStep = 'ledger'
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)
  await page.locator('.el-tabs__item').filter({ hasText: '成本明细账' }).first().click()
  await page.waitForTimeout(1200)
  const ledgerNote = flat(await page.locator('.note').first().innerText().catch(() => ''))
  check('明细账说明写清「回放不读实时台账」',
    ledgerNote.includes('回放') && ledgerNote.includes('不读实时台账'), ledgerNote.slice(0, 120))
  check('明细账说明写清与 1405 的对账口径',
    ledgerNote.includes('1405') && ledgerNote.includes('差异'), ledgerNote.slice(0, 200))
} finally {
  console.log(`\n== ${pass} passed, ${fail} failed ==`)
  if (errors.length) {
    console.log('页面错误：')
    for (const e of errors) console.log('  ' + e)
  }
  await browser.close()
  process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
}
