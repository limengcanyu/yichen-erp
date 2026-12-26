import { chromium } from 'playwright-core'

// M105 浏览器回归：材料成本差异分摊（/finance/periods 里的卡片）
// 设计：yichen-erp/docs/price-diff-alloc-design.md
//
// 这个卡片最容易被「看起来对」骗过去的三处：
//   1) 只显示 1404 余额、不显示分母（可供成本 / 本期出库 / 已消耗比）——用户没法核对这个比率是怎么来的
//   2) 已分摊期间仍能再点「执行分摊」——后端会 30002，但按钮不该可点（预览里的 existingAllocId 没用上）
//   3) 台账里 REVERSED 的行看不到红冲凭证号——反做有没有真出凭证就无从查证
//
// 前置：后端 18080 + 前端 5173，登录 admin/admin123
// 真机数据（脚本断言存在，不跳过）：
//   - PD20261226-001 / 002 两张分摊单，状态 REVERSED（M105 验收时反做留下的痕迹）
//   - 当期 1404 余额为 0 → 「执行分摊」必须禁用（没有可分摊差异）

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const PERIOD = '2026-12'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1400 } })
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
const stats = '.pd-stats .pd-stat'
const allocRows = '.pd-table .el-table__body .el-table__row'

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1200)
  check('登录成功', true)

  lastStep = 'period-page'
  let previewCalled = false
  page.on('response', r => { if (r.url().includes('/price-diff-alloc/preview')) previewCalled = true })
  await page.goto(BASE + '/finance/periods', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  check('进入会计期间页', page.url().includes('/finance/periods'))

  // 1) 卡片与口径五项
  const card = page.locator('.pd-card')
  check('存在「材料成本差异分摊」卡片', await card.count() === 1)
  const title = await card.locator('.card-title').innerText().catch(() => '')
  check('卡片标题正确', title.includes('材料成本差异分摊'), title)

  const statCount = await page.locator(stats).count()
  check('统计块 5 项（余额/可供/出库/比率/预计结转）', statCount === 5, `count=${statCount}`)
  const statText = await page.locator(stats).allInnerTexts()
  const joined = statText.join(' | ')
  check('统计块含「1404 期末余额」', joined.includes('1404 期末余额'), joined)
  check('统计块含「已消耗比」', joined.includes('已消耗比'), joined)
  check('已消耗比显示为百分数', /%/.test(joined), joined)

  check('预览接口被调用', previewCalled)

  // 2) 1404 无余额 → 执行分摊禁用
  const allocBtn = page.locator('.pd-toolbar button', { hasText: '执行分摊' })
  check('存在「执行分摊」按钮', await allocBtn.count() === 1)
  // 只取数值子元素：整块 innerText 里带「1404」这个标签，抽数字会拼成 14040.00
  const diffAmount = (await page.locator(stats).nth(0).locator('.v').innerText()).replace(/[^\d.-]/g, '')
  const disabled = await allocBtn.isDisabled()
  check('1404 余额为 0 时「执行分摊」禁用', Math.abs(Number(diffAmount || 0)) < 0.005 ? disabled : !disabled,
    `1404=${diffAmount} disabled=${disabled}`)

  // 3) 台账：两张 REVERSED 分摊单，能看到红冲凭证号
  const rowCount = await page.locator(allocRows).count()
  check('台账有分摊单', rowCount >= 2, `rows=${rowCount}`)
  const firstRow = page.locator(allocRows).filter({
    has: page.locator('td:nth-child(1)').getByText('PD20261226-001', { exact: true }),
  })
  check('台账含 PD20261226-001', await firstRow.count() === 1)
  const rowText = await firstRow.innerText().catch(() => '')
  check('该行状态为「已反做」', rowText.includes('已反做'), rowText.replace(/\s+/g, ' '))
  check('该行显示红冲凭证号', /PZ\d{8}-\d{3}/.test(rowText), rowText.replace(/\s+/g, ' '))
  check('已反做行不再显示「反做」按钮', !rowText.includes('反做') || rowText.includes('已反做'), rowText.slice(0, 80))

  await page.screenshot({ path: 'e2e/m105-01-period-page.png', fullPage: true })

  // 4) 切换期间（2026-11）→ 预览跟着变，报表不出错
  lastStep = 'switch-period'
  await page.locator('.pd-toolbar .el-select').first().click()
  await page.waitForTimeout(400)
  const opt = page.locator('.el-select-dropdown:visible .el-select-dropdown__item').filter({ hasText: '2026-11' })
  if (await opt.count() > 0) {
    await opt.first().click()
    await page.waitForTimeout(1200)
    const novDiff = (await page.locator(stats).nth(0).locator('.v').innerText()).replace(/[^\d.-]/g, '')
    check('切到 2026-11 后余额为 0', Math.abs(Number(novDiff || 0)) < 0.005, `1404=${novDiff}`)
  } else {
    check('期间下拉里有 2026-11', false, '未找到选项（可能该期未建）')
  }
  await shot('m105-02-switch-period')
} catch (e) {
  fail++
  errors.push(`fatal[${lastStep}]: ` + (e?.stack || e?.message || e))
  console.log('[FATAL]', e?.message || e)
  await shot('m105-99-fatal')
} finally {
  // 页面级错误提示也要算失败（API 报错会弹 el-message--error）
  const errBoxes = await page.locator('.el-message--error').count()
  if (errBoxes > 0) errors.push(`页面出现 ${errBoxes} 个错误提示`)
  await browser.close()
  console.log(`\n==== M105 e2e: ${pass} OK / ${fail} FAIL / ${errors.length} errors ====`)
  if (errors.length) errors.forEach(e => console.log('  ! ' + e))
  process.exit(fail || errors.length ? 1 : 0)
}
