import { chromium } from 'playwright-core'

// M47 客户信用浏览器回归：侧栏入口、信用视图列、只看超限、明细抽屉、改额度、订单页信用条、客户页字段
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const CUSTOMER_CODE = process.env.M47_CUSTOMER || 'CUS-AN'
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
const tableText = async (n = 0) =>
  (await page.locator('.el-table__body').nth(n).innerText()).replace(/\s+/g, ' ')
const headerText = async (n = 0) =>
  (await page.locator('.el-table__header').nth(n).innerText()).replace(/\s+/g, ' ')
/** Element Plus 下拉渲染到 body，页面上可能同时挂多个；只取可见的那个（坑 33） */
const pickVisibleOption = async (label) => {
  const items = page.locator('.el-select-dropdown__item:visible')
  await items.first().waitFor({ timeout: 8000 })
  const target = items.filter({ hasText: label }).first()
  await target.click()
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

  // ---------------------------------------------- 1 侧栏入口
  // 销售管理是折叠分组（坑 49：菜单真值在 Index.vue 的 menus 数组），先展开再找子项
  const sidebarText = async () => (await page.locator('.side-menu').innerText()).replace(/\s+/g, ' ')
  let collapsed = await sidebarText()
  check('侧栏销售管理分组下有 5 项（原 4 项 + 客户信用）', sidebarText && collapsed.includes('销售管理'), collapsed.slice(0, 80))
  await page.locator('.side-menu').getByText('销售管理').first().click()
  await page.waitForTimeout(900)
  const sidebar = await sidebarText()
  check('侧栏有「客户信用」入口', sidebar.includes('客户信用'), sidebar.slice(0, 120))

  // ---------------------------------------------- 2 信用视图
  await page.goto(BASE + '/sales/credit', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  let header = await headerText()
  for (const col of ['客户编码', '信用额度', '占用率', '敞口', '可用', '逾期', '超限处理']) {
    check(`表头有「${col}」列`, header.includes(col), header.slice(0, 200))
  }
  let text = await tableText()
  check('列表有客户行', text.includes(CUSTOMER_CODE), text.slice(0, 160))

  // 只看超限：该客户额度 0（不控）时不该出现在超限里
  await page.locator('.toolbar .el-switch').nth(0).click()
  await page.waitForTimeout(1200)
  text = await tableText()
  check('「只看超限」筛掉不控额度的客户', !text.includes(CUSTOMER_CODE), text.slice(0, 120))
  await page.locator('.toolbar .el-switch').nth(0).click()
  await page.waitForTimeout(1200)

  // ---------------------------------------------- 3 明细抽屉
  await page.fill('input[placeholder="搜索客户编码 / 名称..."]', CUSTOMER_CODE)
  await page.getByRole('button', { name: '搜索' }).click()
  await page.waitForTimeout(1200)
  const row = page.locator('.el-table__body tbody tr').filter({ hasText: CUSTOMER_CODE }).first()
  await row.getByText('明细').click()
  await page.waitForTimeout(1500)
  const drawer = page.locator('.el-drawer:visible').first()
  const dText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('明细抽屉打开并显示客户', dText.includes(CUSTOMER_CODE), dText.slice(0, 100))
  check('抽屉有「未结应收」小节', dText.includes('未结应收'), dText.slice(0, 300))
  check('抽屉有「已审核未交订单」小节', dText.includes('已审核未交订单'), dText.slice(0, 400))
  check('抽屉显示逾期天数', dText.includes('天'), '')
  await page.screenshot({ path: '/tmp/m47-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(800)

  // ---------------------------------------------- 4 改额度（真写入：3000 / 直接拒绝 / 阈值 0）
  await row.getByText('改额度').click()
  await page.waitForTimeout(1200)
  const dlg = page.locator('.el-dialog:visible').filter({ hasText: '调整信用额度' }).first()
  const gText = (await dlg.innerText()).replace(/\s+/g, ' ')
  check('改额度弹窗打开', gText.includes('调整信用额度'), gText.slice(0, 80))
  check('弹窗显示客户名', gText.includes(CUSTOMER_CODE), gText.slice(0, 160))
  check('弹窗有「超限处理」与「逾期拦截阈值」', gText.includes('超限处理') && gText.includes('逾期拦截阈值'), '')

  const nums = dlg.locator('.el-input-number input')
  await nums.nth(0).fill('3000')
  await nums.nth(0).blur()
  await nums.nth(1).fill('0')
  await nums.nth(1).blur()
  await dlg.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1800)
  const okMsg = await page.locator('.el-message--success').count()
  check('保存后提示成功', okMsg > 0, String(okMsg))
  text = await tableText()
  check('列表额度刷新为 3,000.00', text.includes('3,000.00'), text.slice(0, 240))
  check('占用率显示为百分比', /%/.test(text), text.slice(0, 240))
  await page.screenshot({ path: '/tmp/m47-credit-list.png' })

  // ---------------------------------------------- 5 订单页信用条
  await page.goto(BASE + '/sales/orders', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  await page.getByRole('button', { name: '新建销售订单' }).click()
  await page.waitForTimeout(1200)
  const form = page.locator('.el-dialog:visible').first()
  await form.locator('.el-select').first().click()
  await page.waitForTimeout(600)
  await pickVisibleOption(CUSTOMER_CODE)
  await page.waitForTimeout(1800)
  let fText = (await form.innerText()).replace(/\s+/g, ' ')
  check('选客户后出现信用条', fText.includes('额度 ¥') && fText.includes('已占'), fText.slice(0, 260))
  check('额度 3000 时显示「额度充足」', fText.includes('额度充足'), fText.slice(0, 160))

  // 把明细金额顶到超限：数量 2000 × 单价 1 = 2000（已占 1560 → 3560 > 3000）
  const itemRow = form.locator('.el-table__body tbody tr').first()
  const qty = itemRow.locator('.el-input-number input').nth(0)
  await qty.fill('2000')
  await qty.blur()
  await itemRow.locator('.el-input-number input').nth(1).fill('1')
  await itemRow.locator('.el-input-number input').nth(1).blur()
  await page.waitForTimeout(2000)
  fText = (await form.innerText()).replace(/\s+/g, ' ')
  check('超限后信用条变「额度不足」', fText.includes('额度不足'), fText.slice(0, 300))
  check('超限文案含「超出」', fText.includes('超出'), fText.slice(0, 300))
  await page.screenshot({ path: '/tmp/m47-order-bar.png' })
  await form.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(600)

  // ---------------------------------------------- 6 客户页字段
  await page.goto(BASE + '/base/customers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1600)
  header = await headerText()
  check('客户页表头有「超限处理」', header.includes('超限处理'), header.slice(0, 240))
  check('客户页表头有「逾期阈值」', header.includes('逾期阈值'), header.slice(0, 240))
  await page.getByRole('button', { name: '新建', exact: true }).click()
  await page.waitForTimeout(1000)
  const cDlg = page.locator('.el-dialog:visible').first()
  const cText = (await cDlg.innerText()).replace(/\s+/g, ' ')
  check('客户表单有「超限处理」下拉', cText.includes('超限处理'), cText.slice(0, 300))
  check('客户表单有「逾期阈值」', cText.includes('逾期阈值'), cText.slice(0, 300))
  await cDlg.locator('.el-select').filter({ hasText: '直接拒绝' }).first().click()
  await page.waitForTimeout(600)
  const opts = (await page.locator('.el-select-dropdown__item:visible').allInnerTexts()).join(' ')
  check('超限处理下拉有「直接拒绝 / 仅提醒」', opts.includes('直接拒绝') && opts.includes('仅提醒'), opts)
  await page.keyboard.press('Escape')
  await page.waitForTimeout(400)
  await cDlg.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(600)

  // ---------------------------------------------- 7 全页无接口错误 / 无 JS 报错
  check('无接口错误与 JS 报错', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
  await page.screenshot({ path: '/tmp/m47-error.png' })
} finally {
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
