import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 1150 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1]} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1000)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 1 应收页找到目标单
  await page.goto(BASE + '/finance/receivables', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  await page.fill('input[placeholder="搜索应收单号/来源单号..."]', 'YS20261221-002')
  await page.getByRole('button', { name: '搜索' }).click()
  await page.waitForTimeout(1600)
  let rows = page.locator('.el-table__body tbody tr')
  let listText = (await rows.allInnerTexts()).join(' | ').replace(/\s+/g, ' ')
  check('搜到应收单 YS20261221-002', listText.includes('YS20261221-002'), listText.slice(0, 200))
  check('作废前状态「部分核销」、已核销 ¥60.00', listText.includes('部分核销') && listText.includes('60.00'), listText.slice(0, 300))
  await page.screenshot({ path: '/tmp/m45-receivable-before.png' })

  // ---------------------------------------------- 2 核销记录抽屉：已作废行 + 红冲凭证号
  await rows.first().getByText('核销记录').click()
  await page.waitForTimeout(1800)
  const drawer = page.locator('.el-drawer:visible')
  let dText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('核销记录抽屉打开', dText.includes('核销记录'), dText.slice(0, 80))
  check('抽屉含两笔核销 HX20261222-001 / 002', dText.includes('HX20261222-001') && dText.includes('HX20261222-002'), dText.slice(0, 260))
  check('已作废的那笔显示「已作废」标签', dText.includes('已作废'), dText.slice(0, 400))
  check('正常那笔显示「正常」标签', dText.includes('正常'), dText.slice(0, 500))
  check('原凭证号 PZ20261222-002 / PZ20261222-003 都在', dText.includes('PZ20261222-002') && dText.includes('PZ20261222-003'), dText.slice(0, 600))
  check('已作废行带出红冲凭证号 PZ20261222-004', dText.includes('PZ20261222-004'), dText.slice(0, 700))
  check('抽屉底部有作废说明（红字冲销凭证）', dText.includes('红字冲销凭证'), dText.slice(-200))
  await page.screenshot({ path: '/tmp/m45-settlement-history.png' })

  // ---------------------------------------------- 3 点「作废」→ 二次确认弹窗
  const normalRow = drawer.locator('.el-table__body tbody tr').filter({ hasText: 'HX20261222-001' }).first()
  await normalRow.getByText('作废').click()
  await page.waitForTimeout(900)
  const msgBox = page.locator('.el-message-box:visible')
  const boxText = (await msgBox.innerText()).replace(/\s+/g, ' ')
  check('二次确认弹窗出现', await msgBox.count() > 0, boxText.slice(0, 80))
  check('确认文案写明生成红字凭证、不可撤销',
    boxText.includes('红字冲销凭证') && boxText.includes('不可撤销'), boxText.slice(0, 260))
  await page.screenshot({ path: '/tmp/m45-confirm.png' })

  // ---------------------------------------------- 4 确认作废
  await msgBox.getByRole('button', { name: '确认作废' }).click()
  await page.waitForTimeout(2400)
  dText = (await drawer.innerText()).replace(/\s+/g, ' ')
  const reversedCount = (dText.match(/已作废/g) || []).length
  check('两笔核销都显示「已作废」', reversedCount >= 2, 'count=' + reversedCount)
  check('新红冲凭证 PZ20261222-005 出现', dText.includes('PZ20261222-005'), dText.slice(0, 800))
  check('「作废」按钮已消失', await drawer.getByRole('button', { name: '作废', exact: true }).count() === 0)
  await page.screenshot({ path: '/tmp/m45-reversed.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(700)

  // ---------------------------------------------- 5 应收回退到未核销
  await page.getByRole('button', { name: '搜索' }).click()
  await page.waitForTimeout(1800)
  rows = page.locator('.el-table__body tbody tr')
  listText = (await rows.allInnerTexts()).join(' | ').replace(/\s+/g, ' ')
  check('应收状态回到「未核销」', listText.includes('未核销'), listText.slice(0, 300))
  check('已核销金额回到 ¥0.00', listText.includes('0.00'), listText.slice(0, 400))
  await page.screenshot({ path: '/tmp/m45-receivable-after.png' })

  // ---------------------------------------------- 6 凭证页：来源筛选「核销冲销」
  await page.goto(BASE + '/finance/vouchers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  await page.locator('.toolbar .el-select').nth(0).click()
  await page.waitForTimeout(700)
  const bizOptions = await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').allInnerTexts()
  check('凭证来源筛选有「核销冲销」', bizOptions.join('|').includes('核销冲销'), bizOptions.join('|'))
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item')
    .filter({ hasText: '核销冲销' }).first().click()
  await page.waitForTimeout(1800)
  const vText = (await page.locator('.el-table__body').innerText()).replace(/\s+/g, ' ')
  check('筛出核销冲销凭证 PZ20261222-004', vText.includes('PZ20261222-004'), vText.slice(0, 300))
  check('筛出核销冲销凭证 PZ20261222-005', vText.includes('PZ20261222-005'), vText.slice(0, 400))
  check('来源列显示「核销冲销」中文名', vText.includes('核销冲销'), vText.slice(0, 500))
  await page.screenshot({ path: '/tmp/m45-voucher.png' })

  // ---------------------------------------------- 汇总
  console.log('\n--- errors ---')
  console.log(errors.length ? errors.join('\n') : '(none)')
  console.log(`\nRESULT ${pass} pass / ${fail} fail`)
} finally {
  await browser.close()
}
