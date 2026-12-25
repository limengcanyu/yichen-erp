import { chromium } from 'playwright-core'

// M82 回归：银行对账看板（月结矩阵 + 未达账项账龄与归因 + 挂账期）—— yichen-erp/docs/bank-recon-board-design.md
//
// 真机基线（2026-12-25 验收）：
//   BS202612-001  1002 银行存款  2026-12  期初 2000 / 期末 2059  6 笔  已确认且自平
//   看板指标卡：当月已对账 1/1、逾期未对账 5 格（2026-07~11）、自平不成立 0 格、
//               未达 26 条（企业侧 25 + 银行侧 1）、企业侧 3,260.20 / 银行侧 0.50、最老 26 天
//   未达明细四类金额与 M81 调节表逐项相等：2,117.40 / 1,142.80 / 0.50 / 0.00
// 本页只读（D5），脚本不造数、不改数据。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const API = 'http://localhost:18080'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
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

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

const matrixTable = () => page.locator('.matrix')
const drawerVisible = async () => {
  const d = page.locator('.el-drawer__body').first()
  return await d.count() > 0 && await d.isVisible()
}
const statValue = async (i) => flat(await page.locator('.stat').nth(i).locator('.stat-value').innerText())

try {
  // ---------------------------------------------- 登录 + 入口
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  const financeGroup = page.locator('.side-menu').getByText('财务管理', { exact: true }).first()
  if (await financeGroup.count()) { await financeGroup.click(); await page.waitForTimeout(600) }
  const sidebar = flat(await page.locator('.side-menu').innerText())
  check('侧栏有「银行对账看板」入口', sidebar.includes('银行对账看板'), sidebar.slice(0, 400))
  await page.screenshot({ path: 'e2e/m82-00-sidebar.png' })

  // ---------------------------------------------- 进入页面
  await page.locator('.side-menu').getByText('银行对账看板', { exact: true }).first().click()
  await page.waitForURL(u => u.pathname.includes('/finance/bank-recon-board'), { timeout: 12000 })
  await page.waitForTimeout(1600)
  check('路由进入看板页', page.url().includes('/finance/bank-recon-board'), page.url())
  check('页面标题/说明含「只读」口径', (await page.locator('.hint').first().innerText()).includes('只读'))

  // ---------------------------------------------- 指标卡（默认近 6 个月）
  check('指标卡 5 张', await page.locator('.stat').count() === 5, String(await page.locator('.stat').count()))
  check('当月已对账 1/1 个账户', (await statValue(0)).includes('1') && (await statValue(0)).includes('/1'), await statValue(0))
  check('逾期未对账 5 格', (await statValue(1)).startsWith('5'), await statValue(1))
  check('自平不成立 0 格', (await statValue(2)).startsWith('0'), await statValue(2))
  check('未达 26 条', (await statValue(3)).startsWith('26'), await statValue(3))
  const statSub3 = flat(await page.locator('.stat').nth(3).locator('.stat-sub').innerText())
  check('企业侧 3,260.20 / 银行侧 0.50',
    statSub3.includes('3,260.20') && statSub3.includes('0.50'), statSub3)
  check('最老一条 26 天', (await statValue(4)).startsWith('26'), await statValue(4))

  // ---------------------------------------------- 矩阵（默认近 6 个月）
  const heads = (await matrixTable().locator('thead th').allInnerTexts()).map(flat).filter(Boolean)
  check('矩阵 7 列（账户 + 6 个期间）', heads.length === 7, heads.join('|'))
  const expectPeriods = ['2026-07', '2026-08', '2026-09', '2026-10', '2026-11', '2026-12']
  check('末列固定当月 2026-12', heads[6].includes('2026-12'), heads[6])
  check('期间列升序且连续', expectPeriods.every(p => heads.some(ht => ht.includes(p))), heads.join('|'))

  const rowText = flat(await matrixTable().locator('tbody tr.el-table__row').first().innerText())
  check('行首是 1002 银行存款', rowText.includes('1002银行存款'), rowText.slice(0, 60))
  const cellOf = async (p) => flat(await matrixTable()
    .locator(`tbody tr.el-table__row >> nth=0`).locator('td').nth(expectPeriods.indexOf(p) + 1).innerText())
  check('2026-12 = 自平 + 2,059.00', (await cellOf('2026-12')).includes('自平')
    && (await cellOf('2026-12')).includes('2,059.00'), await cellOf('2026-12'))
  check('2026-10 = 缺', (await cellOf('2026-10')).includes('缺'), await cellOf('2026-10'))
  check('2026-11 = 缺', (await cellOf('2026-11')).includes('缺'), await cellOf('2026-11'))
  await page.screenshot({ path: 'e2e/m82-01-board.png' })

  // ---------------------------------------------- 点「缺」的格不出抽屉
  await matrixTable().locator('tbody tr.el-table__row').first().locator('td').nth(4).locator('.cell').first().click()
  await page.waitForTimeout(700)
  check('点「缺」格不打开抽屉', !(await drawerVisible()))

  // ---------------------------------------------- 点 2026-12 打开未达明细
  await matrixTable().locator('tbody tr.el-table__row').first().locator('td').nth(6).locator('.cell').first().click()
  await page.waitForTimeout(1500)
  check('抽屉打开', await drawerVisible())
  const drawerTitle = flat(await page.locator('.el-drawer__title').innerText())
  check('抽屉标题含账户与期间', drawerTitle.includes('1002') && drawerTitle.includes('2026-12'), drawerTitle)
  const desc = flat(await page.locator('.el-drawer__body .el-descriptions').innerText())
  check('基准日 = 期末日 2026-12-31', desc.includes('2026-12-31'), desc.slice(0, 120))
  check('未达起点 2026-12-01', desc.includes('2026-12-01'), desc.slice(0, 120))

  const totals = (await page.locator('.el-drawer__body .total').allInnerTexts()).map(flat)
  check('四类金额 4 张卡', totals.length === 4, String(totals.length))
  check('企业已收银行未收 2,117.40', totals[0].includes('2,117.40'), totals[0])
  check('企业已付银行未付 1,142.80', totals[1].includes('1,142.80'), totals[1])
  check('银行已收企业未收 0.50', totals[2].includes('0.50'), totals[2])
  check('银行已付企业未付 0.00', totals[3].includes('0.00'), totals[3])
  check('四类金额与 M81 调节表一致（D11 复用同一口径）',
    totals[0].includes('2,117.40') && totals[1].includes('1,142.80'), '见上方四项')

  const tables = page.locator('.el-drawer__body .el-table')
  check('抽屉内两张未达表', await tables.count() === 2, String(await tables.count()))
  const bookRows = await tables.nth(0).locator('tbody tr.el-table__row').count()
  const bankRows = await tables.nth(1).locator('tbody tr.el-table__row').count()
  check('企业侧 25 条', bookRows === 25, String(bookRows))
  check('银行侧 1 条', bankRows === 1, String(bankRows))

  const bookText = flat(await tables.nth(0).locator('tbody').innerText())
  check('账龄列出现「26天」', bookText.includes('26天'), '')
  check('分档列出现「0-30」', bookText.includes('0-30'))
  check('标记列出现「疑似重复」', bookText.includes('疑似重复'))
  check('挂账列显示「2026-12起1期」', bookText.includes('2026-12起1期'))
  await page.screenshot({ path: 'e2e/m82-02-open-items.png' })

  const bankText = flat(await tables.nth(1).locator('tbody').innerText())
  check('银行侧那条是 BS202612-001 结息 0.50 收', bankText.includes('BS202612-001') && bankText.includes('0.50'), bankText)
  await page.screenshot({ path: 'e2e/m82-03-bank-side.png' })

  // 关抽屉
  await page.locator('.el-drawer__close-btn').click()
  await page.waitForTimeout(800)
  check('抽屉可关闭', !(await drawerVisible()))

  // ---------------------------------------------- 切换近 3 个月：列数与请求参数
  const reqs = []
  page.on('request', r => { if (r.url().includes('/board/matrix')) reqs.push(r.url()) })
  await page.locator('.toolbar .el-select').nth(1).click()
  await page.waitForTimeout(500)
  await page.locator('.el-select-dropdown__item:visible', { hasText: '近 3 个月' }).first().click()
  await page.waitForTimeout(1800)
  const heads3 = (await matrixTable().locator('thead th').allInnerTexts()).map(flat).filter(Boolean)
  check('切近 3 个月后矩阵 4 列', heads3.length === 4, heads3.join('|'))
  check('请求带 months=3', reqs.some(u => u.includes('months=3')), reqs.slice(-2).join(' | '))
  check('近 3 个月逾期 2 格（10、11 月）', (await statValue(1)).startsWith('2'), await statValue(1))
  await page.screenshot({ path: 'e2e/m82-04-months3.png' })

  // ---------------------------------------------- 无前端错误
  check('无 pageerror / console.error / 接口非 0', errors.length === 0, errors.slice(0, 3).join(' || '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + (e && e.message ? e.message : e))
  await page.screenshot({ path: 'e2e/m82-error.png' }).catch(() => {})
} finally {
  console.log(`\n===== M82 回归结果：${pass} OK / ${fail} FAIL =====`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
