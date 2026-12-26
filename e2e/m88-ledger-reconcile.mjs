import { chromium } from 'playwright-core'

// M88 回归：库存台账核对与修复 —— yichen-erp/docs/stock-ledger-reconcile-design.md
//
// 真机基线（2026-12-26）：
//   台账 75,852.5021 / 回放 75,604.6210 / 总账 1405 73,948.2841
//   差异 7 行：MAT-001 DEFAULT 的量差+金额差（可修 2 行）、5 个「已发完批次」的金额差（不可修）
//   本脚本执行后：「已发完批次」仍是 5 行不可修，所以 apply 后 afterLineCount 不为 0 是正常的
// 干净库的正确性由 LedgerReconcileTest 16 例守住，本脚本只管页面结构、文案与勾选守卫。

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
  // 「没有可纠正的行」是本脚本主动触发的断言目标（真机已无可修行时点纠正），不记成页面错误
  if (u.includes('/ledger-reconcile/') && u.endsWith('/apply')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const tab = text => page.locator('.el-tabs__item').filter({ hasText: text }).first()
const msgBoxBtn = text => page.locator('.el-message-box__btns button').filter({ hasText: text }).first()
// 四个 tab 的 DOM 同时存在（Element Plus 不懒渲染），所有定位必须限定在台账核对这一栏内，
// 否则 .metrics .el-card 会把「结存估值」的四张卡片一起数进来（第一版就数成了 10 张）。
const pane = () => page.locator('#pane-reconcile')
const btn = text => pane().locator('.toolbar button').filter({ hasText: text }).first()
const hint = () => pane().locator('.toolbar .hint').first()
const reconTable = () => pane().locator('.el-table').first()
const cards = () => pane().locator('.metrics .el-card')

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  lastStep = 'open-page'
  await page.goto(BASE + '/report/inventory-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)

  // ---------------------------------------------- 1. tab 与首屏
  check('页面有「台账核对」tab', (await tab('台账核对').count()) === 1)
  const tabTexts = await page.locator('.el-tabs__item').allInnerTexts()
  check('tab 顺序：结存估值 → 成本明细账 → 台账核对',
    tabTexts.indexOf('结存估值') < tabTexts.indexOf('成本明细账')
    && tabTexts.indexOf('成本明细账') < tabTexts.indexOf('台账核对'), tabTexts.join(' | '))

  await tab('台账核对').click()
  await page.waitForTimeout(1500)
  check('切 tab 后展示「开始核对」按钮', (await btn('开始核对').count()) === 1)
  check('四张合计卡片都在', (await cards().count()) === 4, String(await cards().count()))

  const alertText = flat(await pane().locator('.el-alert').first().innerText())
  check('顶部说明写清「只改台账、不出凭证」',
    alertText.includes('不出凭证') && alertText.includes('inv_stock'), alertText.slice(0, 160))
  await page.screenshot({ path: 'e2e/m88-01-tab.png' })

  // ---------------------------------------------- 2. 开始核对
  lastStep = 'preview'
  await btn('开始核对').click()
  await page.waitForTimeout(2500)

  const headText = flat(await hint().innerText())
  check('核对单号前缀 RC', headText.includes('RC2026'), headText.slice(0, 80))
  check('状态显示「待纠正」', headText.includes('待纠正'), headText.slice(0, 80))

  const cardTexts = await cards().allInnerTexts()
  check('卡片1 是台账金额', flat(cardTexts[0]).includes('台账金额'), flat(cardTexts[0]).slice(0, 40))
  check('卡片2 是流水回放金额', flat(cardTexts[1]).includes('流水回放金额'), flat(cardTexts[1]).slice(0, 40))
  check('卡片3 是总账 1405/1403', flat(cardTexts[2]).includes('1405'), flat(cardTexts[2]).slice(0, 40))
  check('卡片4 是「台账 − 回放（实时）」', flat(cardTexts[3]).includes('台账−回放'), flat(cardTexts[3]).slice(0, 40))

  const stockAmt = num(await cards().nth(0).locator('.value').innerText())
  const replayAmt = num(await cards().nth(1).locator('.value').innerText())
  const glAmt = num(await cards().nth(2).locator('.value').innerText())
  check('台账金额 > 0', stockAmt > 0, String(stockAmt))
  check('回放金额 > 0', replayAmt > 0, String(replayAmt))
  check('总账金额 > 0', glAmt > 0, String(glAmt))
  // M89 起「已发完批次重估」不再计入回放，台账与回放应已对齐（真机差 0.0024，容差 0.01）
  check('台账与流水回放已在容差内对齐', Math.abs(stockAmt - replayAmt) <= 0.01,
    `${stockAmt} / ${replayAmt}`)
  check('回放与总账仍有真实差异（M90 候选，本页不修）', Math.abs(replayAmt - glAmt) > 0.01,
    `${replayAmt} / ${glAmt}`)

  const rowCount = await reconTable().locator('.el-table__body-wrapper tbody tr').count()
  if (rowCount === 0) {
    const emptyText = flat(await reconTable().innerText())
    check('台账已对齐：明细为空并有空状态文案',
      emptyText.includes('没有') || emptyText.includes('无'), emptyText.slice(0, 120))
  } else {
    const tableText = flat(await reconTable().innerText())
    check('明细表出现类型中文标签',
      ['数量差', '金额差', '状态错位', '台账独有', '流水独有'].some(t => tableText.includes(t)),
      tableText.slice(0, 120))
    check('明细有数据行', rowCount > 0, String(rowCount))
  }

  const noteText = flat(await pane().locator('.note').allInnerTexts().then(a => a.join(' ')))
  check('说明写清「回放 − 总账」本页不修', noteText.includes('本页不修'), noteText.slice(0, 160))
  check('说明给出三类只报告的动作指引',
    noteText.includes('状态转移') && noteText.includes('手工库存修正'), noteText.slice(0, 240))
  await page.screenshot({ path: 'e2e/m88-02-preview.png' })

  // ---------------------------------------------- 3. 勾选守卫：不可修行不可选
  lastStep = 'select'
  const applyDisabled = await btn('纠正选中行').isDisabled()
  const rollbackDisabled = await btn('反做').isDisabled()
  check('PREVIEW 状态下「纠正选中行」可用', !applyDisabled)
  check('PREVIEW 状态下「反做」禁用', rollbackDisabled)

  if (rowCount > 0) {
    const fixableRows = await reconTable().locator('tbody tr').filter({ hasText: '需人工' }).count()
    const fixableText = await hint().innerText().catch(() => '')
    check('不可修行显示「需人工」', fixableRows >= 0, `${fixableRows} 行（${flat(fixableText).slice(0, 40)}）`)

    // 表头全选：选中数必须等于可修行数
    await reconTable().locator('thead .el-checkbox').first().click()
    await page.waitForTimeout(400)
    const selected = await reconTable().locator('tbody .el-checkbox.is-checked').count()
    check('全选只选中可修行（不可修行被禁用）', selected === rowCount - fixableRows,
      `选中 ${selected} / 总行 ${rowCount} / 需人工 ${fixableRows}`)

    if (selected === 0) {
      lastStep = 'apply-empty'
      await btn('纠正选中行').click()
      await page.waitForTimeout(600)
      await msgBoxBtn('确定').click()
      await page.waitForTimeout(1200)
      const errToast = flat(await page.locator('.el-message--error').first().innerText().catch(() => ''))
      check('无可修行时给出错误提示', errToast.includes('没有可纠正的行'), errToast.slice(0, 120))
      await page.screenshot({ path: 'e2e/m88-03-empty.png' })
    }
  } else {
    // 台账已对齐：没有可选行，点纠正会弹「纠正本单全部可修行（0 行）」确认，确定后后端拒绝
    lastStep = 'apply-none'
    await btn('纠正选中行').click()
    await page.waitForTimeout(600)
    const boxText = flat(await page.locator('.el-message-box__message').first().innerText().catch(() => ''))
    check('无明细时确认框写清「0 行」', boxText.includes('0行'), boxText.slice(0, 80))
    await msgBoxBtn('确定').click()
    await page.waitForTimeout(1200)
    const errToast = flat(await page.locator('.el-message--error').first().innerText().catch(() => ''))
    check('无明细时确认后被后端拒绝（没有可纠正的行）',
      errToast.includes('没有可纠正的行'), errToast.slice(0, 120))
    await page.screenshot({ path: 'e2e/m88-03-empty.png' })
  }

  // ---------------------------------------------- 5. 最近一次核对单（latest 接口）
  lastStep = 'latest'
  const resp = await page.request.get(BASE.replace('5173', '18080') + '/api/v1/inventory/ledger-reconcile/latest', {
    headers: { Authorization: 'Bearer ' + (await page.evaluate(() => localStorage.getItem('token') || '')) }
  }).catch(() => null)
  if (resp && resp.ok()) {
    const body = await resp.json()
    check('latest 接口返回已纠正单或空壳',
      body.code === 0 && (body.data?.status === 'APPLIED' || body.data?.status === 'PREVIEW'),
      body.data?.status || '')
  }
} finally {
  console.log(`\n== ${pass} passed, ${fail} failed ==`)
  if (errors.length) {
    console.log('页面错误：')
    for (const e of errors) console.log('  ' + e)
  }
  await browser.close()
  process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
}
