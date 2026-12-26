import { chromium } from 'playwright-core'

// M103 浏览器回归：客户信用放行单（/sales/credit-release）
// 设计：yichen-erp/docs/credit-release-design.md
//
// 这个页面最容易被「看起来对」骗过去的四处，脚本就按这四处设计断言：
//   1) 侧栏没有入口（坑 49：菜单在 views/layout/Index.vue 手写，只加路由点不到）
//   2) 「过期」显示成「生效中」——过期是读时判定的派生字段，库里状态仍是 APPROVED
//   3) 详情抽屉少金额快照（落库四列但页面不显示，用户没法核「当时为什么放行」）
//   4) 订单页信用条与放行页脱节：超额订单给不出入口，或者跳过去弹窗没带上订单
//
// 前置：后端 18080 + 前端 5173，登录 admin/admin123
// 真机数据要求（脚本断言存在，不跳过）：
//   - 放行单台账至少有 3 行有效数据，其中一行 APPROVED 且 valid_until 已过期
//   - 客户「放行验收客户」下有草稿订单 SO20261226-003（超额、未提交）

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const EXPIRED_DOC = 'RL20261226-001'
const DRAFT_ORDER = 'SO20261226-003'

const errors = []
// 脚本里有一处「故意用 2 个字的理由提交、期望被拒」，那条 10001 是预期结果，不算缺陷
const EXPECTED = msg => msg.includes('申请理由必填')
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1200 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0 && !EXPECTED(body.message || '')) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 二进制 */ }
})

const shot = name => page.screenshot({ path: `e2e/${name}.png`, fullPage: true })
const ROWS = '.el-table__body .el-table__row'
const rowOf = docNo => page.locator(ROWS).filter({ hasText: docNo }).first()

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1200)
  check('登录成功', true)

  // ---------------------------------------------------------------- 侧栏入口（坑 49）
  lastStep = 'menu'
  const salesGroup = page.locator('.side-menu .el-sub-menu__title').filter({ hasText: '销售管理' }).first()
  if ((await salesGroup.count()) > 0) {
    await salesGroup.click()
    await page.waitForTimeout(700)
  }
  const menuItem = page.locator('.side-menu .el-menu-item').filter({ hasText: '信用放行' }).first()
  check('侧栏有「信用放行」入口', (await menuItem.count()) > 0 && await menuItem.isVisible())
  if ((await menuItem.count()) > 0 && await menuItem.isVisible()) {
    await menuItem.click()
    await page.waitForURL(u => u.pathname.includes('/sales/credit-release'), { timeout: 10000 })
    check('点侧栏能进信用放行页', page.url().includes('/sales/credit-release'))
  } else {
    await page.goto(BASE + '/sales/credit-release', { waitUntil: 'networkidle' })
  }
  await page.waitForTimeout(1500)

  // ---------------------------------------------------------------- 台账
  lastStep = 'ledger'
  const rowCount = await page.locator(ROWS).count()
  check('台账有数据', rowCount >= 3, `${rowCount} 行`)
  const heads = (await page.locator('thead').first().innerText()).replace(/\s+/g, ' ')
  check('列头含「放行金额 / 有效期至」', heads.includes('放行金额') && heads.includes('有效期至'), heads.slice(0, 90))

  // 过期 ≠ 状态变化：库里仍是 APPROVED，页面必须显示「已过期」
  const expiredRow = rowOf(EXPIRED_DOC)
  if ((await expiredRow.count()) > 0) {
    const text = (await expiredRow.innerText()).replace(/\s+/g, ' ')
    check('过期单在台账里显示「已过期」而不是「生效中」', text.includes('已过期'), text.slice(0, 120))
  } else {
    check('过期单在台账里显示「已过期」而不是「生效中」', false, `找不到 ${EXPIRED_DOC}`)
  }
  await shot('m103-01-ledger')

  // 只有 SUBMITTED 才有审批按钮；草稿行不该出现「审批」
  lastStep = 'row-actions'
  const draftRowText = await page.locator(ROWS).evaluateAll(rows =>
    rows.map(r => r.innerText.replace(/\s+/g, ' ')).filter(t => t.includes('草稿')))
  check('草稿行不给「审批」按钮', draftRowText.every(t => !t.includes('审批')), draftRowText[0]?.slice(0, 80) || '无草稿行')

  // ---------------------------------------------------------------- 详情抽屉
  lastStep = 'detail'
  await rowOf(EXPIRED_DOC).locator('button', { hasText: '详情' }).first().click()
  await page.waitForTimeout(1200)
  const drawer = page.locator('.el-drawer:visible').last()
  const drawerText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('详情抽屉打开', (await drawer.count()) > 0)
  for (const label of ['放行金额', '本单金额', '建单敞口', '当时额度', '有效期至', '放行理由']) {
    check(`详情含「${label}」快照`, drawerText.includes(label))
  }
  await shot('m103-02-detail')
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------------------------- 订单页信用条 → 申请放行
  lastStep = 'order-credit-bar'
  await page.goto(BASE + '/sales/orders', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const orderRow = rowOf(DRAFT_ORDER)
  if ((await orderRow.count()) > 0) {
    await orderRow.locator('button', { hasText: '编辑' }).first().click()
    await page.waitForTimeout(1600)
    const bar = page.locator('.credit-bar').first()
    const barText = (await bar.count()) > 0 ? (await bar.innerText()).replace(/\s+/g, ' ') : ''
    check('超额草稿订单的信用条是「额度不足」', barText.includes('额度不足'), barText.slice(0, 100))
    const applyBtn = bar.locator('button', { hasText: '申请放行' }).first()
    check('信用条给出「申请放行」入口', (await applyBtn.count()) > 0)
    if ((await applyBtn.count()) > 0) {
      await applyBtn.click()
      await page.waitForURL(u => u.pathname.includes('/sales/credit-release'), { timeout: 10000 })
      await page.waitForTimeout(1500)
      check('跳转带上 orderId', page.url().includes('orderId='), page.url())
      const dialog = page.locator('.el-dialog:visible').last()
      check('放行单建单弹窗自动打开', (await dialog.count()) > 0)
      const dlgText = (await dialog.count()) > 0 ? (await dialog.innerText()).replace(/\s+/g, ' ') : ''
      check('弹窗带上了来源订单号', dlgText.includes(DRAFT_ORDER), dlgText.slice(0, 120))
      // 理由是必填且后端要求 ≥4 字：填 2 个字提交必须被拒（提示出来，弹窗不关）
      const reason = dialog.locator('textarea').first()
      if ((await reason.count()) > 0) {
        await reason.fill('短')
        await dialog.locator('button', { hasText: '保存草稿' }).first().click()
        await page.waitForTimeout(1500)
        const msg = await page.locator('.el-message').allInnerTexts()
        check('短理由被拒（提示文案出现）', msg.some(t => t.includes('理由')), (msg[0] || '').slice(0, 80))
      }
      await shot('m103-03-apply-from-order')
    }
  } else {
    check('超额草稿订单的信用条是「额度不足」', false, `找不到 ${DRAFT_ORDER}`)
  }
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 @' + lastStep + ' → ' + (e?.message || e))
} finally {
  if (errors.length) {
    console.log(`\n${errors.length} 条前端/接口错误：`)
    errors.slice(0, 12).forEach(t => console.log('  - ' + t))
  }
  console.log(`\n结果：${pass} OK / ${fail} FAIL / ${errors.length} errors`)
  await browser.close()
  process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
}
