import { chromium } from 'playwright-core'

// M72 回归：存货库龄与呆滞分析 —— yichen-erp/docs/stock-aging-design.md
// 关键断言：
//  1) 侧栏「报表分析」下有「库龄分析」入口（坑 49：侧栏真值在 Index.vue 手写数组）
//  2) 六档卡片齐全（0-30 / 31-60 / 61-90 / 91-180 / 180 天以上 / 无入库日期）
//  3) 点「180 天以上」卡片 = 把该档写进筛选：明细只剩 1 行、本筛选合计变成该档金额，
//     而**台账合计不动**（设计 D7：范围 vs 视图，改视图不能改对账口径）
//  4) 再点一次卡片 = 取消筛选，行数回到全量
//  5) 呆滞筛选 DEAD 只剩 AGING-E2E-OLD（200 天前入库、从未出库）
//  6) 库龄列悬浮出「分层明细」（FIFO 估算的层，不是逐批实际成本）
//  7) 关键字查不到时是中文空态，不是 el-empty 的英文默认文案
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const OLD_BATCH = 'AGING-E2E-OLD'
const NODATE_BATCH = 'AGING-E2E-NODATE'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 80)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

/** 顶部三张指标卡：标签 → 值 */
const metricMap = async () => {
  const texts = await page.locator('.metric-card:visible').allInnerTexts()
  const m = {}
  for (const t of texts) {
    const parts = String(t).split('\n').map(s => s.trim()).filter(Boolean)
    if (parts.length >= 2) m[flat(parts[0])] = flat(parts[1])
  }
  return m
}

/** 六档卡片：档位中文 → { amount, sub } */
const bucketMap = async () => {
  const cards = page.locator('.bucket-card:visible')
  const n = await cards.count()
  const m = {}
  for (let i = 0; i < n; i++) {
    const parts = (await cards.nth(i).innerText()).split('\n').map(s => s.trim()).filter(Boolean)
    m[flat(parts[0])] = { amount: flat(parts[1] || ''), sub: flat(parts[2] || '') }
  }
  return m
}

// 主表加 class="aging-table" 是刻意的：每行的库龄悬浮层里还有一张子表（分层明细），
// 按 .el-table 全局取会数到子表的行（坑 33 同族：必须先锚定到「这一个」）
const rowCount = async () => page.locator('.aging-table tbody tr.el-table__row:visible').count()
const tableText = async () => flat(await page.locator('.aging-table').first().innerText())

const clickBucket = async (label) => {
  await page.locator('.bucket-card', { hasText: label }).first().click()
  await page.waitForTimeout(1400)
}

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(900)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 1 侧栏入口
  const sidebarText = async () => flat(await page.locator('.side-menu').innerText())
  if (!(await sidebarText()).includes('库龄分析')) {
    await page.locator('.side-menu').getByText('报表分析').first().click()
    await page.waitForTimeout(800)
  }
  check('侧栏有「库龄分析」入口', (await sidebarText()).includes('库龄分析'),
    (await sidebarText()).slice(0, 160))
  await page.locator('.side-menu').getByText('库龄分析').first().click()
  await page.waitForURL(u => u.pathname.includes('/report/stock-aging'), { timeout: 15000 })
  // 首次进入要等首屏数据真的回来：dev 模式下新页面懒编译 + 一次内存回放，
  // 固定 sleep 1.8s 在冷启动时会读到 data = null（卡片 0 张、合计 0.00），是假失败
  await page.waitForFunction(() => document.querySelectorAll('.bucket-card').length === 6, { timeout: 30000 })
  await page.waitForTimeout(500)
  check('跳转到库龄分析页', page.url().includes('/report/stock-aging'), page.url())

  // ---------------------------------------------- 2 六档卡片 + 列头
  const buckets = await bucketMap()
  const NAMES = ['0-30天', '31-60天', '61-90天', '91-180天', '180天以上', '无入库日期']
  check('六档卡片齐全', NAMES.every(n => n in buckets), JSON.stringify(Object.keys(buckets)))
  check('「180 天以上」有金额 50.00', buckets['180天以上']?.amount === '50.00',
    JSON.stringify(buckets['180天以上']))
  check('「无入库日期」有金额 250.00', buckets['无入库日期']?.amount === '250.00',
    JSON.stringify(buckets['无入库日期']))

  const headers = flat(await page.locator('.aging-table .el-table__header-wrapper').first().innerText())
  const COLUMNS = ['物料', '仓库', '批次', '结存量', '单价', '金额', '库龄', '最老档位', '最后动销', '停用天数', '标记']
  check('明细 11 列齐全', COLUMNS.every(c => headers.includes(c)), headers)

  const before = await metricMap()
  check('三张指标卡齐全',
    ['台账合计（对账口径）', '本次筛选合计', '回放差额'].every(k => k in before), JSON.stringify(before))
  const ledgerBefore = before['台账合计（对账口径）']
  const fullRows = await rowCount()
  check('首屏明细满一整页（20 行）', fullRows === 20, String(fullRows))
  await page.screenshot({ path: 'e2e/m72-01-overview.png' })

  // ---------------------------------------------- 3 点卡片 = 筛该档（视图不改台账合计）
  await clickBucket('180 天以上')
  const filtered = await metricMap()
  check('筛 180+ 后明细只剩 1 行', (await rowCount()) === 1, String(await rowCount()))
  check('明细里是 AGING-E2E-OLD', (await tableText()).includes(OLD_BATCH), (await tableText()).slice(0, 160))
  check('本次筛选合计 = 50.00', filtered['本次筛选合计'] === '50.00', JSON.stringify(filtered))
  check('台账合计不随分档变（范围 vs 视图）', filtered['台账合计（对账口径）'] === ledgerBefore,
    `${ledgerBefore} → ${filtered['台账合计（对账口径）']}`)
  await page.screenshot({ path: 'e2e/m72-02-bucket-filter.png' })

  // ---------------------------------------------- 4 再点一次 = 取消
  await clickBucket('180 天以上')
  check('再点卡片取消筛选，行数回到 20', (await rowCount()) === 20, String(await rowCount()))

  // ---------------------------------------------- 5 呆滞筛选 DEAD
  const tagSelect = page.locator('.toolbar .el-select').nth(2)
  await tagSelect.click()
  await page.locator('.el-select-dropdown__item:visible', { hasText: '呆滞' }).first().click()
  await page.waitForTimeout(1500)
  check('呆滞筛选只剩 1 行', (await rowCount()) === 1, String(await rowCount()))
  const deadText = await tableText()
  check('呆滞行是 AGING-E2E-OLD', deadText.includes(OLD_BATCH), deadText.slice(0, 160))
  check('标记列显示「呆滞」', deadText.includes('呆滞'), deadText.slice(0, 200))
  check('停用天数 200', deadText.includes('200'), deadText.slice(0, 200))
  await page.screenshot({ path: 'e2e/m72-03-dead.png' })

  // ---------------------------------------------- 6 库龄悬浮出分层明细
  await page.locator('.link-cell').first().hover()
  await page.waitForTimeout(900)
  const pop = page.locator('.el-popover:visible').first()
  const popText = flat(await pop.innerText())
  check('悬浮出「分层明细」', popText.includes('分层明细'), popText.slice(0, 160))
  check('层里带来源单号 AGING-E2E', popText.includes('AGING-E2E'), popText.slice(0, 200))
  await page.screenshot({ path: 'e2e/m72-04-layer-popover.png' })
  await page.mouse.move(0, 0)
  await page.waitForTimeout(500)

  // ---------------------------------------------- 7 空态
  await page.locator('button', { hasText: '重置' }).first().click()
  await page.waitForTimeout(1200)
  await page.fill('input[placeholder="编码或名称"]', 'NOT-EXIST-XXX')
  await page.locator('button', { hasText: '查询' }).first().click()
  await page.waitForTimeout(1400)
  const emptyText = flat(await page.locator('.el-table__empty-block').first().innerText())
  check('空态是中文「该筛选条件下没有记录」', emptyText.includes('没有记录'), emptyText)
  check('空态不是 el-empty 默认英文', !emptyText.includes('No Data'), emptyText)
  await page.screenshot({ path: 'e2e/m72-05-empty.png' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
  await page.screenshot({ path: 'e2e/m72-99-error.png' }).catch(() => {})
} finally {
  check('无前端异常 / 接口非 0', errors.length === 0, errors.slice(0, 3).join(' | '))
  console.log(`\n=== M72 回归：${pass} OK / ${fail} FAIL ===`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
