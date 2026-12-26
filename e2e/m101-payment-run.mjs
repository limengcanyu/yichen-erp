import { chromium } from 'playwright-core'

// M101 浏览器回归：付款排程与批量付款（/finance/payment-run）
// 设计：yichen-erp/docs/payment-run-design.md
//
// 本页有三处最典型的坏法，脚本按这三处设计断言：
//   1) 侧栏没有入口（坑 49：菜单在 views/layout/Index.vue 手写，光加路由点不到）
//   2) 首屏候选区空白 / 报 10001（截止日缺省为今天的那个入口校验，坑 70）
//   3) 勾选后「建付款批」按钮上的张数金额不对、或保存后台账没多一行
// 末尾把这次建的草稿删掉，真机账套不留脏数据。
//
// 前置：后端 18080 + 前端 5173，登录 admin/admin123；真机上要有一张「已执行」的付款批
// （脚本会断言台账里存在 POSTED 行并带凭证号，没有就 FAIL——不要为跑绿而改成跳过）。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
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
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 二进制 */ }
})

const shot = name => page.screenshot({ path: `e2e/${name}.png`, fullPage: true })
const ROWS = '.el-table__body .el-table__row'
const drawer = () => page.locator('.el-drawer:visible').last()

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  // 登录后首屏菜单是异步渲染的，紧接着点分组会点在渲染前的节点上（表现为「DOM 有、就是不可见」）
  await page.waitForTimeout(1200)
  check('登录成功', true)

  // ---------------------------------------------------------------- 侧栏入口（坑 49）
  lastStep = 'menu'
  // 「付款排程」在「财务管理」子菜单里，父级不展开时 DOM 有、但不可见（直接点会 30s 超时）
  const financeGroup = page.locator('.side-menu .el-sub-menu__title').filter({ hasText: '财务管理' }).first()
  if ((await financeGroup.count()) > 0) {
    await financeGroup.click()
    await page.waitForTimeout(800)
  }
  const menuItem = page.locator('.side-menu .el-menu-item')
    .filter({ hasText: '付款排程' }).first()
  check('侧栏有「付款排程」入口', (await menuItem.count()) > 0 && await menuItem.isVisible())
  if ((await menuItem.count()) > 0 && await menuItem.isVisible()) {
    // 财务子菜单项在长列表下方，先滚进视口再点（不滚会点不到）
    await menuItem.scrollIntoViewIfNeeded()
    await menuItem.click()
    await page.waitForURL(u => u.pathname.includes('/finance/payment-run'), { timeout: 10000 })
    check('点侧栏能进付款排程页', page.url().includes('/finance/payment-run'))
  } else {
    await page.goto(BASE + '/finance/payment-run', { waitUntil: 'networkidle' })
  }
  await page.waitForTimeout(1500)

  // ---------------------------------------------------------------- 候选区（首屏不许空白）
  lastStep = 'candidates'
  const groupCards = page.locator('.group')
  const groupCount = await groupCards.count()
  check('首屏候选区有供应商分组', groupCount > 0, `${groupCount} 组`)
  const firstGroup = groupCards.first()
  const groupText = groupCount ? (await firstGroup.innerText()).replace(/\s+/g, ' ') : ''
  check('分组上有供应商名与金额', /\d/.test(groupText) && groupText.length > 4, groupText.slice(0, 70))
  const buildBtn = firstGroup.locator('button').filter({ hasText: /建付款批/ }).first()
  check('分组上有「建付款批」按钮', (await buildBtn.count()) > 0)
  check('未勾选时建批按钮是禁用态', (await buildBtn.count()) > 0 && (await buildBtn.isDisabled()))

  // ---------------------------------------------------------------- 勾选 → 按钮带张数金额
  lastStep = 'select'
  const groupRows = firstGroup.locator(ROWS)
  const candidateRows = await groupRows.count()
  check('分组里有到期应付行', candidateRows > 0, `${candidateRows} 行`)
  await groupRows.first().locator('.el-checkbox').first().click()
  await page.waitForTimeout(500)
  const btnText = (await buildBtn.innerText()).replace(/\s+/g, ' ')
  check('勾选后按钮带张数与金额', /建付款批（1 张 \/ ¥/.test(btnText) && !(await buildBtn.isDisabled()), btnText)
  await shot('m101-01-candidates')

  // ---------------------------------------------------------------- 建批 → 台账多一行
  lastStep = 'create'
  // 台账表用「标题的相邻兄弟」定位：页面上有多个 el-table（候选每组一张），用 .last() 会指错表
  const ledgerTable = page.locator('.section-title:has-text("付款批台账") + .el-table').first()
  const before = await ledgerTable.locator(ROWS).count()
  await buildBtn.click()
  await page.waitForTimeout(900)
  const dialog = page.locator('.el-dialog:visible').last()
  check('建批弹窗能打开', (await dialog.count()) > 0)
  check('弹窗带明细行（勾选带来的）', (await dialog.locator(ROWS).count()) > 0,
    `${await dialog.locator(ROWS).count()} 行`)
  // 改成部分付款：把本次付款额改小，验证「≤ 未结额」这条
  const amountInput = dialog.locator(ROWS).first().locator('input').first()
  await amountInput.fill('50')
  await amountInput.blur()
  await page.waitForTimeout(300)
  const sumText = (await dialog.locator('.sum-line').innerText()).replace(/\s+/g, ' ')
  check('弹窗合计跟着改成 50', /50\.00/.test(sumText), sumText)
  await dialog.locator('.el-dialog__footer button').filter({ hasText: '保存草稿' }).click()
  await page.waitForTimeout(1800)
  const after = await ledgerTable.locator(ROWS).count()
  check('保存后台账多出一行', after === before + 1, `台账 ${before} → ${after} 行`)
  const draftRow = ledgerTable.locator(ROWS).filter({ hasText: /草稿/ }).first()
  check('新行状态是草稿', (await draftRow.count()) > 0)
  await shot('m101-02-ledger')

  // ---------------------------------------------------------------- 已执行行 + 详情抽屉
  lastStep = 'detail'
  const postedRow = ledgerTable.locator(ROWS).filter({ hasText: /已执行/ }).first()
  check('台账里有已执行的付款批', (await postedRow.count()) > 0)
  if ((await postedRow.count()) > 0) {
    const postedText = (await postedRow.innerText()).replace(/\s+/g, ' ')
    check('已执行行显示凭证号 PZ…', /PZ\d{8}-\d{3}/.test(postedText), postedText.slice(0, 90))
    await postedRow.locator('button').filter({ hasText: '详情' }).first().click()
    await page.waitForTimeout(1200)
    const opened = (await drawer().count()) > 0
    const dText = opened ? (await drawer().innerText()).replace(/\s+/g, ' ') : ''
    check('详情抽屉能打开', opened)
    check('详情里有明细表与凭证号', opened && /明细/.test(dText) && /PZ\d{8}-\d{3}/.test(dText), dText.slice(0, 90))
    await shot('m101-03-detail')
    await page.keyboard.press('Escape')
    await page.waitForTimeout(600)
  }

  // ---------------------------------------------------------------- 清掉本次草稿（不留脏数据）
  lastStep = 'cleanup'
  const delBtn = draftRow.locator('button').filter({ hasText: '删除' }).first()
  if ((await delBtn.count()) > 0) {
    await delBtn.click()
    // 确认框是挂到 body 的 popper，700ms 里可能还没渲染出来就点了（点了个空，草稿还在）
    await page.locator('.el-message-box:visible').first().waitFor({ state: 'visible', timeout: 8000 })
    const delDone = page.waitForResponse(r => r.url().includes('/v1/finance/payment-run/')
      && r.request().method() === 'DELETE', { timeout: 15000 }).catch(() => null)
    await page.locator('.el-message-box:visible .el-message-box__btns button')
      .filter({ hasText: /确认删除|确定|OK/ }).first().click()
    await delDone
    await page.waitForTimeout(1200)
    const left = await ledgerTable.locator(ROWS).filter({ hasText: /草稿/ }).count()
    check('草稿已删除（台账不再有草稿行）', left === 0, `剩余草稿 ${left} 行`)
  } else {
    check('草稿行有删除按钮', false)
  }

  check('全程无 pageerror', errors.filter(e => e.startsWith('pageerror')).length === 0)
  check('全程无 code!==0 的接口响应', errors.filter(e => e.startsWith('api ')).length === 0)
} catch (e) {
  fail++
  console.log(`[FAIL] 脚本异常（step=${lastStep}）→ ${e?.message || e}`)
  await shot('m101-99-error')
} finally {
  if (errors.length) {
    console.log('\n---- 收集到的错误 ----')
    for (const e of errors.slice(0, 20)) console.log('  ' + e)
  }
  console.log(`\n合计：${pass} OK / ${fail} FAIL`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
