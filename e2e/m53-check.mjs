import { chromium } from 'playwright-core'

// M53 回归：会计科目体系补全后，资产负债表从 8 行明细扩到 25 行 + 5 个分组标题。
// 关键断言：5 个分组标题按 subSection 插入、4 个小计行、明细之和等于合计、
// 新科目（原材料/应付职工薪酬/应交税费/预付账款/无形资产/资本公积/盈余公积）各有归处、
// 无 unmapped 黄条、借贷平衡。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1400 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
let bsCalls = 0
page.on('response', async r => {
  if (r.url().includes('/reports/balance-sheet')) bsCalls++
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
const num = (s) => {
  const t = String(s).trim()
  if (!/[\d]/.test(t)) return 0
  const n = Number(t.replace(/[^\d.-]/g, ''))
  return t.includes('(') ? -n : n
}

/** 资产栏 / 负债权益栏 的表格（.sheet 下两个 section） */
const assetTbl = () => page.locator('.sheet section').nth(0)
const liabTbl = () => page.locator('.sheet section').nth(1)

/** 某栏内所有行文本 */
const rowsOf = async (tbl) => {
  const n = await tbl.locator('tbody tr').count()
  const out = []
  for (let i = 0; i < n; i++) {
    out.push((await tbl.locator('tbody tr').nth(i).innerText()).replace(/\s+/g, ' ').trim())
  }
  return out
}

/** 某栏内「名称 → 期末金额」 */
const amountsOf = async (tbl) => {
  const n = await tbl.locator('tbody tr').count()
  const map = {}
  for (let i = 0; i < n; i++) {
    const tr = tbl.locator('tbody tr').nth(i)
    if (await tr.evaluate(el => el.classList.contains('group'))) continue
    const name = (await tr.locator('td').nth(0).innerText()).replace(/\s+/g, ' ').split(' ')[0]
    map[name] = num(await tr.locator('td').nth(1).innerText())
  }
  return map
}

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1000)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 打开资产负债表 ----
  await page.goto(BASE + '/finance/balance-sheet', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)
  check('调用了资产负债表接口', bsCalls > 0, `${bsCalls} 次`)

  // ---- 顶部状态 ----
  const head = (await page.locator('.toolbar').innerText()).replace(/\s+/g, ' ')
  check('显示「借贷平衡」', head.includes('借贷平衡'), head.slice(0, 80))
  check('无「不平」红标', !head.includes('不平'))

  // ---- unmapped 黄条 ----
  const unmappedCount = await page.locator('.unmapped').count()
  check('无未归集科目黄条', unmappedCount === 0, `${unmappedCount} 个黄条`)

  // ---- 分组标题 ----
  const groups = await page.locator('.report tr.group').allInnerTexts()
  const g = groups.map(s => s.replace(/\s+/g, '').trim())
  check('分组标题共 5 个', g.length === 5, g.join(' | '))
  check('资产栏有「流动资产」', g.includes('流动资产'))
  check('资产栏有「非流动资产」', g.includes('非流动资产'))
  check('负债栏有「流动负债」', g.includes('流动负债'))
  check('负债栏有「非流动负债」', g.includes('非流动负债'))
  check('负债栏有「所有者权益」', g.includes('所有者权益'))

  // ---- 小计 / 合计行 ----
  const summaryRows = await page.locator('.report tr.summary').allInnerTexts()
  const subNames = summaryRows.map(s => s.replace(/\s+/g, ' ').trim().split(' ')[0])
  check('小计行共 4 个', summaryRows.length === 4, subNames.join(' | '))
  for (const n of ['流动资产合计', '非流动资产合计', '流动负债合计', '非流动负债合计']) {
    check(`小计行「${n}」存在`, subNames.includes(n))
  }

  // ---- 行数（必须按 class 分四类数：分组标题行也含文字，用文本过滤会把它算进明细）----
  const assetRows = await rowsOf(assetTbl())
  const liabRows = await rowsOf(liabTbl())
  const countBy = async (tbl) => tbl.locator('tbody tr').evaluateAll(els => ({
    group: els.filter(e => e.classList.contains('group')).length,
    summary: els.filter(e => e.classList.contains('summary')).length,
    total: els.filter(e => e.classList.contains('total') && !e.classList.contains('summary')).length,
    detail: els.filter(e => !e.classList.contains('group') && !e.classList.contains('summary') && !e.classList.contains('total')).length,
    all: els.length,
  }))
  const ac = await countBy(assetTbl())
  const lc = await countBy(liabTbl())
  check('资产栏明细 11 行', ac.detail === 11, JSON.stringify(ac))
  check('负债权益栏明细 14 行', lc.detail === 14, JSON.stringify(lc))
  check('资产栏：2 分组 + 2 小计 + 1 合计 = 16 行',
    ac.group === 2 && ac.summary === 2 && ac.total === 1 && ac.all === 16, JSON.stringify(ac))
  check('负债权益栏：3 分组 + 2 小计 + 3 合计 = 22 行',
    lc.group === 3 && lc.summary === 2 && lc.total === 3 && lc.all === 22, JSON.stringify(lc))

  // ---- 新科目各有归处 ----
  const assetAmt = await amountsOf(assetTbl())
  const liabAmt = await amountsOf(liabTbl())
  for (const n of ['货币资金', '交易性金融资产', '应收票据', '应收账款', '预付账款', '其他应收款', '存货']) {
    check(`资产新增/既有行「${n}」在列`, n in assetAmt)
  }
  for (const n of ['固定资产', '在建工程', '无形资产', '长期待摊费用']) {
    check(`非流动资产行「${n}」在列`, n in assetAmt)
  }
  for (const n of ['短期借款', '应付票据', '应付账款', '预收账款', '应付职工薪酬', '应交税费', '其他应付款']) {
    check(`流动负债行「${n}」在列`, n in liabAmt)
  }
  for (const n of ['长期借款', '递延收益', '实收资本', '资本公积', '盈余公积', '本年利润', '未分配利润']) {
    check(`负债权益行「${n}」在列`, n in liabAmt)
  }

  // ---- 存货行含原材料与制造费用编码 ----
  const inventoryRow = assetRows.find(t => t.startsWith('存货'))
  check('存货行覆盖 1403 原材料', !!inventoryRow && inventoryRow.includes('1403'), inventoryRow || '')
  check('存货行覆盖 5101 制造费用', !!inventoryRow && inventoryRow.includes('5101'))

  // ---- 数字三向勾稽 ----
  const totalAssets = assetAmt['资产合计']
  const totalLiab = liabAmt['负债合计']
  const totalEquity = liabAmt['所有者权益合计']
  const totalBoth = liabAmt['负债和所有者权益合计']
  check('流动资产合计 + 非流动资产合计 = 资产合计',
    Math.abs(assetAmt['流动资产合计'] + assetAmt['非流动资产合计'] - totalAssets) < 0.02,
    `${assetAmt['流动资产合计']} + ${assetAmt['非流动资产合计']} vs ${totalAssets}`)
  check('流动负债合计 + 非流动负债合计 = 负债合计',
    Math.abs(liabAmt['流动负债合计'] + liabAmt['非流动负债合计'] - totalLiab) < 0.02,
    `${liabAmt['流动负债合计']} + ${liabAmt['非流动负债合计']} vs ${totalLiab}`)
  check('负债合计 + 所有者权益合计 = 负债和所有者权益合计',
    Math.abs(totalLiab + totalEquity - totalBoth) < 0.02,
    `${totalLiab} + ${totalEquity} vs ${totalBoth}`)
  check('资产合计 = 负债和所有者权益合计',
    Math.abs(totalAssets - totalBoth) < 0.02, `${totalAssets} vs ${totalBoth}`)

  // ---- 明细之和等于合计（前端视角的 D5 断言）----
  const assetDetailSum = Object.entries(assetAmt)
    .filter(([k]) => !k.includes('合计'))
    .reduce((s, [, v]) => s + v, 0)
  check('资产明细之和 = 资产合计（前端侧校验）',
    Math.abs(assetDetailSum - totalAssets) < 0.02, `${assetDetailSum.toFixed(2)} vs ${totalAssets}`)

  // ---- 真机基线数字（与 M51/M52 同源）----
  check('资产合计 82,227.79', Math.abs(totalAssets - 82227.79) < 0.02, String(totalAssets))
  check('本年利润 −7,520.01', Math.abs(liabAmt['本年利润'] + 7520.01) < 0.02, String(liabAmt['本年利润']))

  // ---- 无前端错误 ----
  check('无 pageerror / console error / api 非 0', errors.length === 0, errors.slice(0, 3).join(' | '))

  await page.screenshot({ path: 'e2e/m53-balance-sheet.png', fullPage: true })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常: ' + e.message)
  await page.screenshot({ path: 'e2e/m53-error.png', fullPage: true }).catch(() => {})
} finally {
  await browser.close()
  console.log(`\n通过 ${pass} / 失败 ${fail}`)
  process.exit(fail ? 1 : 0)
}
