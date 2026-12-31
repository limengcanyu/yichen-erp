import { chromium } from 'playwright-core'

// M128 浏览器回归：5002 余额分解去重与闸门分级
// 设计：yichen-erp/docs/variance-breakdown-regroup-design.md §4 D4 / §6
//
// 覆盖：余额三数（账面 / 理想 / 需先修账）与接口一致 → 成因表 2 行（重估凭证多记 / 工费两种估算不可比），
//       每行带「需先修账」「结转时一并摊」tag → 口径差那句说明在场且金额与 absorbedAmount 一致 →
//       「确认结转」灰掉 → 勾选强制解锁 → 预演重置勾选 → 确认框带【强制结转】与 blockingAmount
//       （点取消，不在真机落单）
//
// 前置：后端 18080 为含 M128 字段的版本，前端 5173 dev server 在跑。
// 跑法：仓库根执行 node e2e/m128-variance-regroup.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/report/production-cost'
const PERIOD = '2026-12'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const money = (v) => Number(v || 0).toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || '')))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/') || !u.includes('/variance-close')) return
  try {
    const body = await r.json()
    // 本脚本刻意不触发 30002（点确认结转时直接取消），所以这里出现任何非 0 都是真失败
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api variance-close code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 忽略 */ }
})

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await Promise.all([
    page.waitForResponse(r => r.url().includes('/auth/login'), { timeout: 20000 }).catch(() => null),
    page.getByRole('button', { name: /登\s*录/ }).click()
  ])
  await page.waitForTimeout(1500)

  // ---------------------------------------------------------------- 1. 切期间并查询
  lastStep = 'open-page'
  await page.goto(BASE + ROUTE, { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const periodInput = page.locator('.el-date-editor input').first()
  await periodInput.fill(PERIOD)
  await page.keyboard.press('Enter')
  await page.waitForTimeout(600)
  const [preview] = await Promise.all([
    page.waitForResponse(r => r.url().includes('/variance-close/preview'), { timeout: 30000 }).catch(() => null),
    page.getByRole('button', { name: /结转预演/ }).click()
  ])
  check('结转预演接口已返回', !!preview, preview ? String(preview.status()) : '无响应')
  const body = preview ? await preview.json() : {}
  const bd = body?.data?.balanceBreakdown || {}
  check('接口带 balanceBreakdown', !!body?.data?.balanceBreakdown)
  check('接口带 blockingAmount / absorbedAmount（M128 新字段）',
    bd.blockingAmount !== undefined && bd.absorbedAmount !== undefined,
    `blocking ${bd.blockingAmount} / absorbed ${bd.absorbedAmount}`)
  check('待清理 = 账面 − 理想',
    Math.abs(Number(bd.balance) - Number(bd.idealBalance) - Number(bd.contaminatedAmount)) < 0.005,
    `账面 ${bd.balance} / 理想 ${bd.idealBalance} / 待清理 ${bd.contaminatedAmount}`)
  check('分解硬等式成立（ideal + Σitems + unexplained = balance）',
    Math.abs(Number(bd.idealBalance) + (bd.items || []).reduce((s, i) => s + Number(i.amount), 0)
      + Number(bd.unexplainedAmount) - Number(bd.balance)) < 0.005,
    JSON.stringify(bd.items?.map(i => i.amount)))
  const items = bd.items || []
  check('M128 起只剩两项（原「完工该拆未拆」与「口径订正」已合并）', items.length === 2,
    items.map(i => i.code).join(','))
  check('两项 severity 分别是 FIXABLE / ABSORBED',
    items[0]?.severity === 'FIXABLE' && items[1]?.severity === 'ABSORBED',
    `${items[0]?.severity} / ${items[1]?.severity}`)

  // ---------------------------------------------------------------- 2. 余额三数
  lastStep = 'panel'
  const panel = page.locator('.vb-panel').first()
  check('页面有余额分解块', await panel.count() === 1)
  const headText = (await panel.locator('.vb-head').innerText()).replace(/\s+/g, ' ')
  check('显示账面余额', headText.includes('账面余额 ' + money(bd.balance)), headText)
  check('显示理想余额', headText.includes('理想余额 ' + money(bd.idealBalance)), headText)
  check('第三个数字是「需先修账」= blockingAmount', headText.includes('需先修账 ' + money(bd.blockingAmount)), headText)
  check('不再显示 M127 的「待清理 1,095.19」', !headText.includes('待清理'), headText)

  // ---------------------------------------------------------------- 3. 成因表两行 + 处置 tag
  lastStep = 'clean-flag'
  const clean = Boolean(bd.clean)
  check('真机 2026-12 判为不干净（重估凭证多记仍在）', clean === false, `clean=${bd.clean}`)
  check('提示「直接结转会被后端拒绝」', headText.includes('会被后端拒绝'), headText)
  const rows = panel.locator('.el-table__body tr')
  check('成因表 2 行', await rows.count() === 2, `${await rows.count()} 行`)
  const texts = []
  for (let i = 0; i < 2; i++) texts.push((await rows.nth(i).innerText()).replace(/\s+/g, ' '))
  check('第 1 行 = 重估凭证比流水多记', texts[0].includes('重估凭证比流水多记'), texts[0].slice(0, 60))
  check('第 1 行金额与接口一致', texts[0].includes(money(items[0]?.amount)), money(items[0]?.amount))
  check('第 1 行带「需先修账」tag', texts[0].includes('需先修账'), texts[0].slice(0, 60))
  check('第 2 行 = 工费两种估算不可比', texts[1].includes('工费两种估算不可比'), texts[1].slice(0, 60))
  check('第 2 行金额与接口一致', texts[1].includes(money(items[1]?.amount)), money(items[1]?.amount))
  check('第 2 行带「结转时一并摊」tag', texts[1].includes('结转时一并摊'), texts[1].slice(0, 60))
  // 定宽列要按「最长值 + padding」算（AGENTS 坑 59）：6 字 tag 在 112px 里会被裁成「结转时一并…」
  const clipInfo = await rows.nth(1).locator('.el-tag').evaluate(el => {
    const r = el.getBoundingClientRect()
    const txt = el.textContent.trim()
    return { w: Math.round(r.width), empty: txt.length === 0 }
  })
  const tagClip = await rows.nth(1).locator('.el-tag').evaluate(el => el.scrollWidth > el.clientWidth + 1)
  check('第 2 行 tag 完整显示未被裁字', !tagClip, `tag 宽 ${clipInfo.w}px`)
  const header = await panel.locator('.el-table__header').innerText()
  check('成因表有「处置」列（tag 所在）', header.includes('处置'), header)
  check('成因表说明列不再叫「怎么修」（ABSORBED 项没有修法）', !header.includes('怎么修'), header)
  const absorbedNote = (await panel.locator('.vb-note').allInnerTexts()).join(' ')
  check('口径差那句说明在场且金额与 absorbedAmount 一致',
    absorbedNote.includes(money(bd.absorbedAmount)) && absorbedNote.includes('不需要处理'),
    absorbedNote.slice(0, 120))
  await page.screenshot({ path: 'e2e/m128-01-regroup.png', fullPage: false })

  // ---------------------------------------------------------------- 4. 按钮灰掉 → 勾选解锁
  lastStep = 'gate-buttons'
  const closeBtn = page.getByRole('button', { name: '确认结转' })
  const reasonInput = panel.locator('input[placeholder^="强制理由"]')
  check('「确认结转」默认禁用', await closeBtn.isDisabled())
  check('强制理由输入框默认不显示', await reasonInput.count() === 0)
  const ackText = (await panel.locator('.el-checkbox').first().innerText()).replace(/\s+/g, ' ')
  check('勾选框文案报的是 blockingAmount 不是待清理', ackText.includes(money(bd.blockingAmount)), ackText)
  await panel.locator('.el-checkbox').first().click()
  await page.waitForTimeout(300)
  check('勾选强制后「确认结转」解锁', !(await closeBtn.isDisabled()))
  check('勾选后出现强制理由输入框', await reasonInput.count() === 1)
  await page.screenshot({ path: 'e2e/m128-02-force.png', fullPage: false })

  // 预演会重置勾选，避免「上次勾的」被带进下一次结转
  const [again] = await Promise.all([
    page.waitForResponse(r => r.url().includes('/variance-close/preview'), { timeout: 30000 }).catch(() => null),
    page.getByRole('button', { name: /结转预演/ }).click()
  ])
  check('二次预演正常返回', !!again)
  await page.waitForTimeout(500)
  check('预演后强制勾选被重置', await closeBtn.isDisabled())
  check('预演后理由输入框收起', await reasonInput.count() === 0)

  // 再勾一次，点确认结转后的确认框应带【强制结转】；随后取消，不落单
  await panel.locator('.el-checkbox').first().click()
  await page.waitForTimeout(300)
  await closeBtn.click()
  await page.waitForTimeout(800)
  const box = page.locator('.el-message-box').first()
  check('弹出确认结转对话框', await box.count() === 1)
  const boxText = (await box.innerText()).replace(/\s+/g, ' ')
  check('确认框带【强制结转】字样', boxText.includes('强制结转'), boxText.slice(0, 140))
  check('确认框报的是 blockingAmount', boxText.includes(money(bd.blockingAmount)), boxText.slice(0, 160))
  check('确认框提示「建议先按成因表修账再结」', boxText.includes('建议先按成因表修账再结'))
  await page.screenshot({ path: 'e2e/m128-03-confirm.png', fullPage: false })
  await box.getByRole('button', { name: /取\s*消/ }).click()
  await page.waitForTimeout(500)
  check('取消后没有生成结转单（页面仍未结转）',
    await page.locator('.el-alert--warning:has-text("强制结转")').count() === 0)
} catch (e) {
  fail++
  console.log(`[FAIL] 执行中断 @${lastStep} → ${e?.message}`)
} finally {
  check('全程无前端报错（pageerror / console.error / variance-close 接口 code≠0）', errors.length === 0,
    errors.slice(0, 5).join(' | '))
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
