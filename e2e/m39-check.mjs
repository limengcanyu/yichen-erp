import { chromium } from 'playwright-core'

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1500, height: 1100 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ---------------------------------------------- 1 侧边栏入口
  await page.waitForTimeout(1200)
  const menu = page.locator('.side-menu')
  const financeNode = menu.locator('li, div').filter({ hasText: '财务管理' }).first()
  await financeNode.click().catch(() => {})
  await page.waitForTimeout(800)
  check('侧边栏有「固定资产」入口', await menu.getByText('固定资产', { exact: true }).count() > 0)

  // ---------------------------------------------- 2 打开页面
  await page.goto(BASE + '/finance/assets', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const title = await page.locator('.card-title').first().innerText().catch(() => '')
  check('页面标题为固定资产台账', title.includes('固定资产台账'), title)

  // ---------------------------------------------- 3 汇总指标
  const metrics = await page.locator('.metric').allInnerTexts()
  const joined = metrics.join(' | ').replace(/\s+/g, ' ')
  check('汇总有 4 个指标块', metrics.length === 4, String(metrics.length))
  check('在用资产 1 台', joined.includes('在用资产') && /1\s*台/.test(joined), joined.slice(0, 80))
  check('原值合计 ¥6,000', joined.includes('6,000') || joined.includes('6000'), joined)
  check('累计折旧 ¥500', /累计折旧[\s\S]*500/.test(joined), joined)
  check('账面净值 ¥5,500', /账面净值[\s\S]*5,500/.test(joined) || joined.includes('5,500'), joined)

  // ---------------------------------------------- 4 分类卡
  const cats = await page.locator('.cat-item').allInnerTexts()
  const catText = cats.join(' | ').replace(/\s+/g, ' ')
  check('分类卡只统计在用（电子设备）', catText.includes('电子设备') && !catText.includes('机器设备'), catText.slice(0, 90))

  // ---------------------------------------------- 5 表格
  const headers = await page.locator('.el-table__header th').allInnerTexts()
  const hJoined = headers.join('|')
  check('表格有「折旧进度」列', hJoined.includes('折旧进度'))
  check('表格有「累计折旧」「净值」列', hJoined.includes('累计折旧') && hJoined.includes('净值'))

  const rows = page.locator('.list-card .el-table__body-wrapper tbody tr')
  const rowCount = await rows.count()
  check('表格 2 行（1 在用 + 1 已处置）', rowCount === 2, String(rowCount))

  const inUseRow = rows.filter({ hasText: '办公电脑' }).first()
  const inUseText = (await inUseRow.innerText()).replace(/\s+/g, ' ')
  check('在用行状态为「在用」', inUseText.includes('在用'))
  check('在用行类别显示中文「电子设备」', inUseText.includes('电子设备'), inUseText.slice(0, 100))
  check('在用行折旧进度 1 / 12 个月', /1\s*\/\s*12\s*个月/.test(inUseText), inUseText)

  const disposedRow = rows.filter({ hasText: '数控车床' }).first()
  const disposedText = (await disposedRow.innerText()).replace(/\s+/g, ' ')
  check('已处置行状态为「已处置」', disposedText.includes('已处置'))
  check('已处置行不再显示折旧进度', !/个月/.test(disposedText), disposedText.slice(0, 100))
  check('已处置行净值 11,525', disposedText.includes('11,525'), disposedText)

  // ---------------------------------------------- 6 新建表单
  await page.locator('button:has-text("新建卡片")').first().click()
  await page.waitForTimeout(900)
  const labels = await page.locator('.el-dialog:visible .el-form-item__label').allInnerTexts()
  const lJoined = labels.join('|')
  for (const need of ['资产名称', '资产类别', '原值', '残值率', '使用月数']) {
    check(`新建表单有「${need}」`, lJoined.includes(need))
  }
  const tip = await page.locator('.el-dialog:visible .form-tip').first().innerText().catch(() => '')
  check('表单提示说明月折旧额公式与启用记账', tip.includes('1601') && tip.includes('1002'), tip.slice(0, 80))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 7 月度折旧弹窗
  await page.locator('button:has-text("月度折旧")').first().click()
  await page.waitForTimeout(1500)
  const depTitle = await page.locator('.el-dialog:visible .el-dialog__title').first().innerText().catch(() => '')
  check('折旧弹窗标题为「月度折旧」', depTitle.includes('月度折旧'), depTitle)

  const periodVal = await page.locator('.el-dialog:visible .el-date-editor input').first().inputValue()
  check('计提期间默认上月（2026-11）', periodVal === '2026-11', periodVal)

  const depRows = page.locator('.el-dialog:visible .el-table__body-wrapper tbody tr')
  const depCount = await depRows.count()
  check('11 月折旧明细 2 行', depCount === 2, String(depCount))
  const depSum = await page.locator('.el-dialog:visible .dep-sum').first().innerText().catch(() => '')
  check('合计显示 2 台 / ¥975', depSum.includes('2') && depSum.includes('975'), depSum.replace(/\s+/g, ' '))

  const depVoucher = (await depRows.first().innerText()).replace(/\s+/g, ' ')
  check('明细行带凭证号 PZ', depVoucher.includes('PZ'), depVoucher)

  const depTip = await page.locator('.el-dialog:visible .dep-tip').first().innerText().catch(() => '')
  check('弹窗说明 6602/1602 与 biz_id', depTip.includes('6602') && depTip.includes('1602'), depTip.slice(0, 70))

  await page.locator('.el-dialog:visible button:has-text("取消"), .el-dialog:visible .el-dialog__headerbtn').first().click().catch(() => {})
  await page.keyboard.press('Escape')
  await page.waitForTimeout(600)

  // ---------------------------------------------- 8 明细抽屉
  await inUseRow.locator('button:has-text("明细")').first().click()
  await page.waitForTimeout(1400)
  const drawer = page.locator('.el-drawer')
  const drawerText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('明细抽屉显示资产编号', drawerText.includes('FA'), drawerText.slice(0, 80))
  check('明细抽屉有「折旧记录（1 期）」', /折旧记录（1 期）/.test(drawerText), drawerText.slice(0, 160))
  check('明细抽屉列出 2026-11 折旧行', drawerText.includes('2026-11'))
  check('明细抽屉显示购入凭证', drawerText.includes('PZ2026'))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(500)

  // ---------------------------------------------- 9 报废按钮只在在用行出现
  const inUseButtons = await inUseRow.locator('button').allInnerTexts()
  check('在用行有「报废」按钮', inUseButtons.some(b => b.includes('报废')), inUseButtons.join(','))
  const disposedButtons = await disposedRow.locator('button').allInnerTexts()
  check('已处置行没有「报废」「编辑」按钮',
    !disposedButtons.some(b => b.includes('报废') || b.includes('编辑')), disposedButtons.join(','))

  // ---------------------------------------------- 10 状态筛选可选中（可见下拉）
  await page.locator('.list-card .el-select').nth(1).click()
  await page.waitForTimeout(700)
  const visibleOptions = page.locator('.el-select-dropdown__item')
  const optCount = await visibleOptions.count()
  const texts = []
  for (let i = 0; i < optCount; i++) {
    const el = visibleOptions.nth(i)
    if ((await el.boundingBox())?.height > 0) texts.push((await el.innerText()).trim())
  }
  check('状态下拉三项（草稿/在用/已处置）',
    texts.includes('草稿') && texts.includes('在用') && texts.includes('已处置'), texts.join(','))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(400)
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常: ' + e.message)
} finally {
  const fatal = errors.filter(e => !/favicon|ResizeObserver|Failed to load resource/i.test(e))
  if (fatal.length) {
    console.log('\n--- 控制台错误 ---')
    fatal.slice(0, 10).forEach(e => console.log('  ' + e))
  }
  console.log(`\n合计 ${pass + fail} 项：OK ${pass} / FAIL ${fail} / 控制台错误 ${fatal.length}`)
  await browser.close()
}
