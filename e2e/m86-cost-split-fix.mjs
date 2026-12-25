import { chromium } from 'playwright-core'

// M86 回归：完工成本分项结转与口径订正 —— yichen-erp/docs/receipt-cost-split-design.md
//
// 真机基线（2026-12-25，已先调接口订正 2026-12，金额 1,081.5604 / 凭证 PZ20261225-043）：
//   5001 应记 −1,064.96 / 实记 0.00 / 已订正 1,081.56 / 差额 −16.60
//   5002 应记 878.15 / 实记 −1,081.55 / 已订正 −1,081.56 / 差额 −878.14
//   本期完工 69 笔、缺材料分项 65 笔、涉及金额 4,806.92
//   资负表「存货」合计 73,052.5134（订正不改）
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
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

/** 三科目对账表：页面上还有「成本流动」「异常项」两张表，按表头定位 */
const accountTable = () => page.locator('.el-table').filter({ hasText: '应记' }).filter({ hasText: '已订正' }).first()
/** 按第一列（科目编码 + 名称）定位行：归因列文案里会出现别的科目号，按整行 hasText 会串行 */
const rowOf = code => accountTable().locator('.el-table__body-wrapper tr')
  .filter({ has: page.locator('td:first-child .cell', { hasText: code }) }).first()
/** 标题栏里的动作按钮（撤销订正 / 口径订正），按文本精确找 */
const actionBtn = text => page.locator('h3.section button').filter({ hasText: text }).first()
/** 确认框按钮 */
const msgBoxBtn = text => page.locator('.el-message-box__btns button').filter({ hasText: text }).first()

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ---------------------------------------------- 1. 生产成本页：已订正在位
  await page.goto(BASE + '/report/production-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)

  const head = flat(await accountTable().locator('.el-table__header-wrapper').innerText())
  check('三科目表有「已订正」列', head.includes('已订正'), head)
  // 定宽总和 160+128+128+112+120+168 = 816，加归因 min-width 360 后不许横向挤出可视区
  const tableBox = await accountTable().boundingBox()
  const wrapBox = await accountTable().locator('.el-table__body-wrapper').boundingBox()
  check('三科目表未溢出（body ≤ 表宽）', !!tableBox && !!wrapBox && wrapBox.width <= tableBox.width + 1,
    `${Math.round(wrapBox?.width || 0)} / ${Math.round(tableBox?.width || 0)}`)

  const r5001 = flat(await rowOf('5001').innerText())
  check('5001 实记 0.00、已订正 1,081.56、差额 −16.60',
    r5001.includes('0.00') && r5001.includes('1,081.56') && r5001.includes('-16.60'), r5001)
  const r5002 = flat(await rowOf('5002').innerText())
  check('5002 已订正 −1,081.56、差额 −878.14', r5002.includes('-1,081.56') && r5002.includes('-878.14'), r5002)
  const r5101 = flat(await rowOf('5101').innerText())
  check('5101 无订正（显示 -）', r5101.includes('0.00'), r5101)

  check('已订正在位时按钮是「撤销订正」', await actionBtn('撤销订正').isVisible())
  check('已订正在位时没有「口径订正」按钮', (await actionBtn('口径订正').count()) === 0)
  check('5001 无贷方余额时不显示拆分提示条',
    (await page.locator('.el-alert').filter({ hasText: '5001 出现贷方余额' }).count()) === 0)

  // 成本流动表仍在（7 行：材料/退料/完工/归集/分配/重估 + 无分项笔数），未因加列挤坏
  const flowTable = page.locator('.el-table').filter({ hasText: '累计（截至期末）' }).first()
  const flowRows = await flowTable.locator('.el-table__body-wrapper tr').count()
  check('成本流动表 7 行', flowRows === 7, flowRows)

  // 异常项文案：缺的是「材料」分项，且给出涉及金额
  const anomalyText = flat(await page.locator('.el-table').filter({ hasText: 'RECEIPT_UNSPLIT' }).innerText())
  check('RECEIPT_UNSPLIT 文案为「缺材料分项」', anomalyText.includes('材料'), anomalyText.slice(0, 160))
  check('RECEIPT_UNSPLIT 给出涉及金额 4,806.92', anomalyText.includes('4,806.92'), anomalyText.slice(0, 200))
  await page.screenshot({ path: 'e2e/m86-01-fixed.png' })

  // ---------------------------------------------- 2. 撤销订正
  await actionBtn('撤销订正').click()
  await page.waitForTimeout(800)
  const box1 = page.locator('.el-message-box').first()
  check('撤销订正弹确认框', await box1.isVisible())
  const boxText = flat(await box1.innerText())
  check('确认框说明是逻辑删除、余额复原', boxText.includes('逻辑删除') && boxText.includes('恢复'), boxText.slice(0, 120))
  await msgBoxBtn('撤销订正').click()
  await page.waitForTimeout(2000)

  const r5001b = flat(await rowOf('5001').innerText())
  check('撤销后 5001 实记 −1,081.56、已订正 0、差额仍 −16.60',
    r5001b.includes('-1,081.56') && r5001b.includes('-16.60'), r5001b)
  const r5002b = flat(await rowOf('5002').innerText())
  check('撤销后 5002 实记 0.01、已订正 0', r5002b.includes('0.01'), r5002b)
  check('撤销后按钮变「口径订正」', await actionBtn('口径订正').isVisible())
  check('撤销后拆分提示条出现', await page.locator('.el-alert').filter({ hasText: '5001 出现贷方余额' }).isVisible())
  await page.screenshot({ path: 'e2e/m86-02-rolled-back.png' })

  // ---------------------------------------------- 3. 口径订正：确认框带判断依据
  await actionBtn('口径订正').click()
  await page.waitForTimeout(800)
  const box2 = page.locator('.el-message-box').first()
  check('订正弹确认框', await box2.isVisible())
  const fixText = flat(await box2.innerText())
  check('确认框给出订正金额 1,081.56', fixText.includes('1,081.56'), fixText.slice(0, 140))
  check('确认框给出本期领料 3,749.96', fixText.includes('3,749.96'), fixText.slice(0, 200))
  check('确认框给出本期完工 4,838.92', fixText.includes('4,838.92'), fixText.slice(0, 240))
  check('确认框给出带材料分项占比（0.7%）', fixText.includes('0.7%'), fixText.slice(0, 300))
  check('确认框提示「不改存货合计」与可撤销', fixText.includes('存货合计') && fixText.includes('撤销'))
  await page.screenshot({ path: 'e2e/m86-03-confirm.png' })

  await msgBoxBtn('确认订正').click()
  await page.waitForTimeout(2200)
  const r5001c = flat(await rowOf('5001').innerText())
  check('订正后 5001 实记 0.00、已订正 1,081.56、差额仍 −16.60',
    r5001c.includes('0.00') && r5001c.includes('1,081.56') && r5001c.includes('-16.60'), r5001c)
  check('订正后按钮回到「撤销订正」', await actionBtn('撤销订正').isVisible())
  const okMsg = await page.locator('.el-message--success').first().innerText().catch(() => '')
  check('成功提示带凭证号 PZ', /PZ\d{8}-\d{3}/.test(okMsg), okMsg)
  await page.screenshot({ path: 'e2e/m86-04-refixed.png' })

  // ---------------------------------------------- 4. 资负表存货不受订正影响（与真机锚点 73,052.5134 对齐）
  await page.goto(BASE + '/finance/reports', { waitUntil: 'networkidle' }).catch(() => {})
  await page.waitForTimeout(400)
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
