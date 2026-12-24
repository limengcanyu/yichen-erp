import { chromium } from 'playwright-core'

// M71 回归：序列号全链追溯报表（按单据 / 按物料 / 按客户）—— yichen-erp/docs/serial-trace-report-design.md
// 关键断言：
//  1) 侧栏「报表分析」下有「序列号追溯」入口（坑 49：菜单真值在 Index.vue）
//  2) 按单据：SD20261224-001（报废处置单）能查到 SN2026-M68-NEW，动作=序列号报废、方向 OUT、数量 -1、状态已报废
//  3) 指标卡六张都渲染，且「其他（已出库 / 未知）」不是 "00"（后端 long 转字符串，前端漏 Number 就会拼接）
//  4) 按物料：选序列号测试整机 → total 13，卡片 在库7 / 已售3 / 已报废1 / 检验不合格2
//  5) 状态筛选「已报废」只剩 1 行
//  6) 按客户：端到端客户 → 出现 SN2026-A003 + SD20261224-005，且不含批次物料噪音（batch_no=DEFAULT / MAT-001 那条）
//  7) 「履历」按钮打开的抽屉能显示该件的流水
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const SCRAP_DOC = 'SD20261224-001'
const SCRAP_SN = 'SN2026-M68-NEW'
const CUSTOMER = 'CUS-E2E'
const SOLD_SN = 'SN2026-A003'
const SOLD_DOC = 'SD20261224-005'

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

/** Element Plus 下拉渲染到 body，只取可见的那个（坑 33） */
const pickVisibleOption = async (label) => {
  const items = page.locator('.el-select-dropdown__item:visible')
  await items.first().waitFor({ timeout: 8000 })
  await items.filter({ hasText: label }).first().click()
}

/** 卡片按「标签→值」读成 map，避免 13 这种数字在别处误命中 */
const cardMap = async () => {
  const texts = await page.locator('.metric-card:visible').allInnerTexts()
  const m = {}
  for (const t of texts) {
    const parts = String(t).split('\n').map(s => s.trim()).filter(Boolean)
    if (parts.length >= 2) m[flat(parts[0])] = flat(parts[1])
  }
  return m
}

const activeTableText = async () => flat(await page.locator('.el-tab-pane:visible .el-table__body').first().innerText())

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
  if (!(await sidebarText()).includes('序列号追溯')) {
    await page.locator('.side-menu').getByText('报表分析').first().click()
    await page.waitForTimeout(800)
  }
  check('侧栏有「序列号追溯」入口', (await sidebarText()).includes('序列号追溯'),
    (await sidebarText()).slice(0, 140))
  await page.locator('.side-menu').getByText('序列号追溯').first().click()
  await page.waitForTimeout(1500)
  check('跳转到追溯报表页', page.url().includes('/report/serial-trace'), page.url())

  // ---------------------------------------------- 2 按单据
  const tabs = flat(await page.locator('.el-tabs__header').first().innerText())
  check('三个维度 tab 都在', tabs.includes('按单据') && tabs.includes('按物料') && tabs.includes('按客户'), tabs)

  await page.fill('input[placeholder*="出库 / 收货"]', SCRAP_DOC)
  await page.locator('.el-tab-pane:visible button', { hasText: '查询' }).first().click()
  await page.waitForTimeout(1500)
  const docText = await activeTableText()
  check(`按单据 ${SCRAP_DOC} 查到 ${SCRAP_SN}`, docText.includes(SCRAP_SN), docText.slice(0, 160))
  check('本单动作显示「序列号报废」', docText.includes('序列号报废'), docText.slice(0, 200))
  check('数量显示 -1', docText.includes('-1'), docText.slice(0, 200))
  check('状态显示「已报废」', docText.includes('已报废'), docText.slice(0, 200))
  check('在库列显示「不在库」', docText.includes('不在库'), docText.slice(0, 200))
  check('检验结论显示「不合格」', docText.includes('不合格'), docText.slice(0, 240))
  await page.screenshot({ path: 'e2e/m71-01-by-doc.png' })

  // 指标卡（按单据维度）
  const docCards = await cardMap()
  check('指标卡六张齐全', ['总件数', '在库', '已售出', '已报废', '检验不合格', '其他（已出库/未知）']
    .every(k => Object.keys(docCards).includes(k)), JSON.stringify(docCards))
  check('报废单维度「已报废」= 1', docCards['已报废'] === '1', JSON.stringify(docCards))
  check('「其他（已出库/未知）」不是 "00" 拼接', docCards['其他（已出库/未知）'] !== '00',
    JSON.stringify(docCards))

  // ---------------------------------------------- 3 履历抽屉
  await page.locator('.el-tab-pane:visible .el-table__row').first().locator('button', { hasText: '履历' })
    .first().click()
  await page.waitForTimeout(1500)
  const drawer = page.locator('.el-drawer:visible').first()
  const drawerText = flat(await drawer.innerText())
  check('履历抽屉打开且带出该序列号', drawerText.includes(SCRAP_SN), drawerText.slice(0, 160))
  await page.screenshot({ path: 'e2e/m71-02-trace-drawer.png' })
  await drawer.locator('.el-drawer__close-btn').first().click().catch(() => {})
  await page.waitForTimeout(700)

  // ---------------------------------------------- 4 按物料
  await page.locator('.el-tabs__item', { hasText: '按物料' }).first().click()
  await page.waitForTimeout(800)
  const pane = page.locator('.el-tab-pane:visible').first()
  await pane.locator('.el-select').first().click()
  await pickVisibleOption('SN-TEST-01')
  await page.waitForTimeout(400)
  await pane.locator('button', { hasText: '查询' }).first().click()
  await page.waitForTimeout(1600)
  const matCards = await cardMap()
  check('按物料：总件数 13', matCards['总件数'] === '13', JSON.stringify(matCards))
  check('按物料：在库 7', matCards['在库'] === '7', JSON.stringify(matCards))
  check('按物料：已售出 3', matCards['已售出'] === '3', JSON.stringify(matCards))
  check('按物料：已报废 1', matCards['已报废'] === '1', JSON.stringify(matCards))
  check('按物料：检验不合格 2', matCards['检验不合格'] === '2', JSON.stringify(matCards))
  const matText = await activeTableText()
  check('按物料：列表出现 SN2026-M68-NEW', matText.includes(SCRAP_SN), matText.slice(0, 160))
  await page.screenshot({ path: 'e2e/m71-03-by-material.png' })

  // ---------------------------------------------- 5 状态筛选
  const statusSelect = pane.locator('.el-select').nth(1)
  await statusSelect.click()
  await pickVisibleOption('已报废')
  await page.waitForTimeout(400)
  await pane.locator('button', { hasText: '查询' }).first().click()
  await page.waitForTimeout(1500)
  const onlyScrap = await activeTableText()
  check('状态=已报废 只剩 1 行', onlyScrap.includes(SCRAP_SN) && !onlyScrap.includes('SN2026-A003'),
    onlyScrap.slice(0, 200))

  // ---------------------------------------------- 6 按客户
  await page.locator('.el-tabs__item', { hasText: '按客户' }).first().click()
  await page.waitForTimeout(800)
  const cPane = page.locator('.el-tab-pane:visible').first()
  await cPane.locator('.el-select').first().click()
  await pickVisibleOption(CUSTOMER)
  await page.waitForTimeout(400)
  await cPane.locator('button', { hasText: '查询' }).first().click()
  await page.waitForTimeout(1500)
  const cText = await activeTableText()
  check('按客户：出现已售件', cText.includes(SOLD_SN), cText.slice(0, 200))
  check(`按客户：带出出库单号 ${SOLD_DOC}`, cText.includes(SOLD_DOC), cText.slice(0, 200))
  check('按客户：不含批次物料噪音（DEFAULT）', !cText.includes('DEFAULT'), cText.slice(0, 240))
  check('按客户：不含 MAT-001 标准纸箱', !cText.includes('标准纸箱'), cText.slice(0, 240))
  await page.screenshot({ path: 'e2e/m71-04-by-customer.png' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
  await page.screenshot({ path: 'e2e/m71-99-error.png' }).catch(() => {})
} finally {
  check('无前端异常 / 接口非 0', errors.length === 0, errors.slice(0, 3).join(' | '))
  console.log(`\n=== M71 回归：${pass} OK / ${fail} FAIL ===`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
