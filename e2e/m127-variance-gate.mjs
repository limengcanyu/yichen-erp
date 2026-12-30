import { chromium } from 'playwright-core'

// M127 浏览器回归：5002 差异结转的口径闸门
// 设计：yichen-erp/docs/variance-close-gate-design.md §7
//
// 覆盖：余额三数（账面 / 理想 / 待清理）与接口一致 → 待清理非 0 时成因表 3 行且金额带符号 →
//       「确认结转」按钮灰掉 → 勾选强制后解锁 → 强制勾选框在「结转预演」后重置 →
//       点「确认结转」的确认框里带【强制结转】字样（点取消，不在真机落单）
//
// 前置：后端 18080 为含 M127 字段的版本，前端 5173 dev server 在跑。
// 跑法：仓库根执行 node e2e/m127-variance-gate.mjs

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
  check('待清理 = 账面 − 理想',
    Math.abs(Number(bd.balance) - Number(bd.idealBalance) - Number(bd.contaminatedAmount)) < 0.005,
    `账面 ${bd.balance} / 理想 ${bd.idealBalance} / 待清理 ${bd.contaminatedAmount}`)
  check('分解硬等式成立（ideal + Σitems + unexplained = balance）',
    Math.abs(Number(bd.idealBalance) + (bd.items || []).reduce((s, i) => s + Number(i.amount), 0)
      + Number(bd.unexplainedAmount) - Number(bd.balance)) < 0.005,
    JSON.stringify(bd.items?.map(i => i.amount)))

  // ---------------------------------------------------------------- 2. 余额三数
  lastStep = 'panel'
  const panel = page.locator('.vb-panel').first()
  check('页面有余额分解块', await panel.count() === 1)
  const headText = (await panel.locator('.vb-head').innerText()).replace(/\s+/g, ' ')
  check('显示账面余额', headText.includes('账面余额 ' + money(bd.balance)), headText)
  check('显示理想余额', headText.includes('理想余额 ' + money(bd.idealBalance)), headText)
  check('显示待清理', headText.includes('待清理 ' + money(bd.contaminatedAmount)), headText)

  // ---------------------------------------------------------------- 3. 干净 / 不干净两种形态
  lastStep = 'clean-flag'
  const clean = Boolean(bd.clean)
  check('待清理非 0 时判为不干净', clean === false, `clean=${bd.clean}`)
  if (!clean) {
    check('提示「直接结转会被后端拒绝」', /结转会被(后端)?拒绝/.test(headText) || headText.includes('会被后端拒绝'), headText)
    const rows = panel.locator('.el-table__body tr')
    check('成因表 3 行', await rows.count() === 3, `${await rows.count()} 行`)
    const texts = []
    for (let i = 0; i < 3; i++) texts.push((await rows.nth(i).innerText()).replace(/\s+/g, ' '))
    const items = bd.items || []
    check('第 1 行 = 重估凭证多记', texts[0].includes('重估凭证多记'), texts[0].slice(0, 60))
    check('第 1 行金额与接口一致', texts[0].includes(money(items[0]?.amount)), money(items[0]?.amount))
    check('第 2 行 = 完工该拆未拆', texts[1].includes('完工该拆未拆'), texts[1].slice(0, 60))
    check('第 2 行金额与接口一致', texts[1].includes(money(items[1]?.amount)), money(items[1]?.amount))
    check('第 3 行 = 口径订正重复计入', texts[2].includes('口径订正重复计入'), texts[2].slice(0, 60))
    check('第 3 行金额与接口一致', texts[2].includes(money(items[2]?.amount)), money(items[2]?.amount))
    check('成因表有「怎么修」列', (await panel.locator('.el-table__header').innerText()).includes('怎么修'))
    await page.screenshot({ path: 'e2e/m127-01-gate.png', fullPage: false })
  }

  // ---------------------------------------------------------------- 4. 按钮灰掉 → 勾选解锁
  lastStep = 'gate-buttons'
  const closeBtn = page.getByRole('button', { name: '确认结转' })
  const reasonInput = panel.locator('input[placeholder^="强制理由"]')
  if (!clean) {
    check('「确认结转」默认禁用', await closeBtn.isDisabled())
    check('强制理由输入框默认不显示', await reasonInput.count() === 0)
    await panel.locator('.el-checkbox').first().click()
    await page.waitForTimeout(300)
    check('勾选强制后「确认结转」解锁', !(await closeBtn.isDisabled()))
    check('勾选后出现强制理由输入框', await reasonInput.count() === 1)
    await page.screenshot({ path: 'e2e/m127-02-force.png', fullPage: false })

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
    check('确认框带【强制结转】字样', boxText.includes('强制结转'), boxText.slice(0, 120))
    check('确认框提示「建议先按成因表修账再结」', boxText.includes('建议先按成因表修账再结'))
    await page.screenshot({ path: 'e2e/m127-03-confirm.png', fullPage: false })
    await box.getByRole('button', { name: /取\s*消/ }).click()
    await page.waitForTimeout(500)
    check('取消后没有生成结转单（页面仍未结转）', await page.locator('.el-alert--warning:has-text("强制结转")').count() === 0)
  } else {
    check('余额干净时「确认结转」可用', !(await closeBtn.isDisabled()))
    check('余额干净时不显示强制勾选框', await panel.locator('.el-checkbox').count() === 0)
  }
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
