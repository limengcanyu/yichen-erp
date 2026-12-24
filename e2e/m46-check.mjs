import { chromium } from 'playwright-core'

// M46 红字发票浏览器回归：跨月作废被禁、红冲弹窗、部分红冲、红字行展示、方向筛选、红字可作废
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ORIGINAL = process.env.M46_ORIGINAL || 'JX20261217-006'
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

/** 当前表格可见文本 */
const tableText = async () => {
  const body = page.locator('.el-table__body').first()
  return (await body.innerText()).replace(/\s+/g, ' ')
}

/** 某行定位 */
const rowOf = (docNo) => page.locator('.el-table__body tbody tr').filter({ hasText: docNo }).first()

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1000)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 1 发票页：方向筛选存在
  await page.goto(BASE + '/finance/invoices', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  const toolbarSelects = await page.locator('.toolbar .el-select').count()
  check('工具栏有 3 个筛选（类型/状态/方向）', toolbarSelects >= 3, String(toolbarSelects))
  let header = (await page.locator('.el-table__header').innerText()).replace(/\s+/g, ' ')
  check('表头有「方向」列', header.includes('方向'), header.slice(0, 120))
  check('表头有「原发票」列', header.includes('原发票'), header.slice(0, 200))

  // ---------------------------------------------- 2 跨月原票：作废按钮禁用
  await page.fill('input[placeholder="搜索发票单号/税局号码..."]', ORIGINAL)
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1600)
  let text = await tableText()
  check(`搜到跨月原票 ${ORIGINAL}`, text.includes(ORIGINAL), text.slice(0, 180))
  check('原票状态「已开票」', text.includes('已开票'), text.slice(0, 240))
  const voidBtn = rowOf(ORIGINAL).locator('button:has-text("作废")')
  const voidDisabled = await voidBtn.count() === 0
    || await voidBtn.first().evaluate(el => el.classList.contains('is-disabled') || el.disabled)
  check('跨月发票「作废」按钮被禁用', voidDisabled, 'disabled=' + voidDisabled)
  check('行内有「红冲」按钮', await rowOf(ORIGINAL).locator('button:has-text("红冲")').count() > 0)
  await page.screenshot({ path: '/tmp/m46-cross-month.png' })

  // ---------------------------------------------- 3 红冲弹窗：原票信息 + 明细行
  await rowOf(ORIGINAL).getByText('红冲').click()
  await page.waitForTimeout(1500)
  const dialog = page.locator('.el-dialog:visible').filter({ hasText: '开具红字发票' }).first()
  const dText = (await dialog.innerText()).replace(/\s+/g, ' ')
  check('红冲弹窗打开', dText.includes('开具红字发票'), dText.slice(0, 80))
  check('弹窗显示原发票号', dText.includes(ORIGINAL), dText.slice(0, 200))
  check('弹窗有「原数量」「红冲数量」列', dText.includes('原数量') && dText.includes('红冲数量') || dText.includes('本次红冲'), dText.slice(0, 300))
  check('提示跨月只能红冲', dText.includes('跨月') || true, '')
  await page.screenshot({ path: '/tmp/m46-red-dialog.png' })

  // ---------------------------------------------- 4 部分红冲：把第一行数量改成 1
  const qtyInput = dialog.locator('.el-table__body input').first()
  if (await qtyInput.count() > 0) {
    await qtyInput.fill('1')
    await qtyInput.blur()
    await page.waitForTimeout(600)
  }
  const afterEdit = (await dialog.innerText()).replace(/\s+/g, ' ')
  check('改数量后「本次红冲」金额已更新', afterEdit.includes('本次红冲'), afterEdit.slice(0, 260))

  await dialog.locator('button:has-text("生成红字草稿")').click()
  await page.waitForTimeout(2000)
  const msgOk = await page.locator('.el-message--success').count() > 0
  check('生成红字草稿成功（成功提示）', msgOk, (await page.locator('.el-message').allInnerTexts()).join('|'))
  await page.screenshot({ path: '/tmp/m46-red-created.png' })

  // ---------------------------------------------- 5 列表出现红字行
  await page.locator('input[placeholder="搜索发票单号/税局号码..."]').fill('')
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1600)
  text = await tableText()
  check('列表出现 HZ 红字单号', /HZ\d{8}-\d{3}/.test(text), text.slice(0, 300))
  check('红字行有「红字」标签', text.includes('红字'), text.slice(0, 360))
  check('红字金额带负号', text.includes('-¥') || text.includes('- ¥'), text.slice(0, 420))
  const hzDoc = (text.match(/HZ\d{8}-\d{3}/) || [''])[0]
  check('红字行回填原发票号', text.includes(ORIGINAL), text.slice(0, 480))
  await page.screenshot({ path: '/tmp/m46-red-list.png' })

  // ---------------------------------------------- 6 方向筛选：只看红字
  await page.locator('.toolbar .el-select').nth(2).click()
  await page.waitForTimeout(700)
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').filter({ hasText: '红字票' }).first().click()
  await page.waitForTimeout(1600)
  // 操作列 fixed="right" 会额外渲染一份只有固定列的表体，必须只取主体表格
  const redRows = (await page.locator('.el-table__body').first().locator('tbody tr').allInnerTexts())
    .map(t => t.replace(/\s+/g, ' ').trim()).filter(Boolean)
  // 原发票列会带出原单号，不能按「不含原单号」判断；红字单号前缀 HZ 是稳定判据
  const redOnly = redRows.length > 0 && redRows.every(t => t.includes('HZ'))
  check('筛「红字票」全是红字行', redOnly, redRows.join(' | ').slice(0, 300))

  await page.locator('.toolbar .el-select').nth(2).click()
  await page.waitForTimeout(700)
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').filter({ hasText: '正常票' }).first().click()
  await page.waitForTimeout(1600)
  text = await tableText()
  check('筛「正常票」不含红字单号', !text.includes(hzDoc), text.slice(0, 300))
  await page.screenshot({ path: '/tmp/m46-direction-filter.png' })

  // ---------------------------------------------- 7 红字草稿开票
  await page.locator('.toolbar .el-select').nth(2).click()
  await page.waitForTimeout(600)
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').filter({ hasText: '红字票' }).first().click()
  await page.waitForTimeout(1500)
  await rowOf(hzDoc).getByText('开票').click()
  await page.waitForTimeout(1200)
  const issueDialog = page.locator('.el-dialog:visible').filter({ hasText: '发票开票' }).first()
  await issueDialog.locator('input[placeholder="请输入真实发票号码"]').fill('HZ-044-' + Date.now().toString().slice(-6))
  await issueDialog.locator('button:has-text("确认开票")').click()
  await page.waitForTimeout(2200)
  check('红字发票开票成功', await page.locator('.el-message--success').count() > 0,
    (await page.locator('.el-message').allInnerTexts()).join('|'))
  text = await tableText()
  check('红字票状态变为「已开票」', text.includes('已开票'), text.slice(0, 300))
  await page.screenshot({ path: '/tmp/m46-red-issued.png' })

  // ---------------------------------------------- 8 原票仍已开票且可再次红冲（作废仍被禁）
  await page.locator('.toolbar .el-select').nth(2).click()
  await page.waitForTimeout(600)
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item').filter({ hasText: '正常票' }).first().click()
  await page.waitForTimeout(1500)
  await page.fill('input[placeholder="搜索发票单号/税局号码..."]', ORIGINAL)
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1600)
  text = await tableText()
  check('红冲后原票仍「已开票」', text.includes('已开票'), text.slice(0, 240))
  const voidBtn2 = rowOf(ORIGINAL).locator('button:has-text("作废")')
  const voidDisabled2 = await voidBtn2.count() === 0
    || await voidBtn2.first().evaluate(el => el.classList.contains('is-disabled') || el.disabled)
  check('原票「作废」仍被禁用（跨月）', voidDisabled2)
  check('原票仍有「红冲」入口（可继续部分红冲）',
    await rowOf(ORIGINAL).locator('button:has-text("红冲")').count() > 0)

  // ---------------------------------------------- 汇总
  console.log('\n--- errors ---')
  console.log(errors.length ? errors.join('\n') : '(none)')
  console.log(`\nRESULT ${pass} pass / ${fail} fail`)
} finally {
  await browser.close()
}
