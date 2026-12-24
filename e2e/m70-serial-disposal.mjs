import { chromium } from 'playwright-core'

// M70 回归：序列号处置单（报废 / 让步接收）—— yichen-erp/docs/serial-disposal-design.md
// 关键断言：
//  1) 侧栏「库存管理」下有「序列号处置」入口（坑 49：菜单真值在 Index.vue）
//  2) 列表列齐（单号/方式/仓库/原因/状态/制单/审核）且已有两张真机单：报废、让步接收
//  3) 详情抽屉能看到明细序列号与结存成本（报废单 = 88.00，与凭证明细一致）
//  4) 新建「让步接收」时，候选抽屉只列检验不合格、在库、未被在途单占用的件
//  5) 建单 → 列表出现草稿 → 删除（清理真机数据）
//  6) 序列号档案里报废件显示「已报废」且没有「判定」按钮（终态不可再判定）
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const SCRAP_DOC = 'SD20261224-001'
const SCRAP_SN = 'SN2026-M68-NEW'
const CONCEDE_DOC = 'SD20261224-002'
const PICK_SN = 'SN-M67-P001'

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

const docNos = async () => {
  const texts = await page.locator('.el-table__body .el-table__row').allInnerTexts()
  return texts.map(t => (flat(t).match(/SD\d{8}-\d{3}/) || [''])[0]).filter(Boolean)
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
  const before = await sidebarText()
  if (!before.includes('序列号处置')) {
    await page.locator('.side-menu').getByText('库存管理').first().click()
    await page.waitForTimeout(800)
  }
  check('侧栏「库存管理」下有「序列号处置」入口', (await sidebarText()).includes('序列号处置'),
    (await sidebarText()).slice(0, 120))
  await page.locator('.side-menu').getByText('序列号处置').first().click()
  await page.waitForTimeout(1500)
  check('跳转到处置单页面', page.url().includes('/inventory/disposals'), page.url())

  // ---------------------------------------------- 2 列表
  const heads = flat(await page.locator('.el-table__header').first().innerText())
  check('表头有「处置方式」', heads.includes('处置方式'), heads.slice(0, 140))
  check('表头有「处置原因」', heads.includes('处置原因'), heads.slice(0, 140))
  check('表头有「审核时间」', heads.includes('审核时间'), heads.slice(0, 140))

  const body = flat(await page.locator('.el-table__body').first().innerText())
  check(`列表有真机报废单 ${SCRAP_DOC}`, body.includes(SCRAP_DOC), body.slice(0, 160))
  check('报废单显示「报废」方式', body.includes('报废'), body.slice(0, 160))
  check(`列表有真机让步接收单 ${CONCEDE_DOC}`, body.includes(CONCEDE_DOC), body.slice(0, 160))
  check('让步单显示「让步接收」', body.includes('让步接收'), body.slice(0, 160))
  check('已审核的单显示「已审核」', body.includes('已审核'), body.slice(0, 160))
  await page.screenshot({ path: 'e2e/m70-01-disposal-list.png' })

  // ---------------------------------------------- 3 详情
  const scrapRow = page.locator('.el-table__row', { hasText: SCRAP_DOC }).first()
  await scrapRow.locator('button', { hasText: '详情' }).first().click()
  await page.waitForTimeout(1200)
  const detail = page.locator('.el-drawer:visible').first()
  const detailText = flat(await detail.innerText())
  check('详情显示明细序列号', detailText.includes(SCRAP_SN), detailText.slice(0, 140))
  check('详情显示结存成本 88.00', detailText.includes('88.00'), detailText.slice(0, 220))
  check('详情显示报废原因', detailText.includes('外观划伤不可修复'), detailText.slice(0, 220))
  await page.screenshot({ path: 'e2e/m70-02-detail.png' })
  await detail.locator('.el-drawer__close-btn').first().click().catch(() => {})
  await page.waitForTimeout(700)

  // ---------------------------------------------- 4 新建：候选抽屉只列不合格件
  const known = await docNos()
  await page.locator('button', { hasText: '新建处置单' }).first().click()
  await page.waitForTimeout(800)
  const dialog = page.locator('.el-dialog:visible').first()
  await dialog.locator('.el-radio-button', { hasText: '让步接收' }).first().click()
  await page.waitForTimeout(400)
  // 仓库：MES成品仓（M67-P001 就在这个仓）
  await dialog.locator('.el-select').first().click()
  await pickVisibleOption('MES成品仓')
  await page.waitForTimeout(500)
  await dialog.locator('button', { hasText: '从不合格件里选' }).first().click()
  await page.waitForTimeout(1200)
  const picker = page.locator('.el-drawer:visible').first()
  const pickerText = flat(await picker.innerText())
  check('候选抽屉说明只列不合格在库件', pickerText.includes('只列检验结论为不合格'), pickerText.slice(0, 80))
  check('候选里有让步接收过的 SN-M67-P001', pickerText.includes(PICK_SN), pickerText.slice(0, 200))
  check('候选里没有已报废件（终态）', !pickerText.includes(SCRAP_SN), pickerText.slice(0, 200))
  await page.screenshot({ path: 'e2e/m70-03-picker.png' })

  const pickRow = picker.locator('.el-table__row', { hasText: PICK_SN }).first()
  await pickRow.locator('.el-checkbox').first().click()
  await page.waitForTimeout(300)
  await picker.locator('button', { hasText: '加入明细' }).first().click()
  await page.waitForTimeout(900)

  const dialogText = flat(await dialog.innerText())
  check('明细里出现所选序列号', dialogText.includes(PICK_SN), dialogText.slice(0, 200))

  // 原因必填守卫：先空原因保存，应被前端或后端拦住
  await dialog.locator('button', { hasText: '保存' }).first().click()
  await page.waitForTimeout(1000)
  const warn = page.locator('.el-message--warning, .el-message--error')
  check('不写原因保存被拦住', (await warn.count()) > 0,
    (await warn.count()) > 0 ? flat(await warn.first().innerText()) : '无提示')
  check('被拦时弹窗未关', (await dialog.count()) > 0, '')

  // 填原因再保存
  // 「处置原因」是单行 input（备注才是 textarea），按 placeholder 精确定位
  await dialog.locator('input[placeholder*="凭什么让步接收"]').first().fill('M70 回归：尺寸超差但可装配于非关键部位')
  await dialog.locator('button', { hasText: '保存' }).first().click()
  await page.waitForTimeout(1800)
  check('保存后弹窗关闭', (await page.locator('.el-dialog:visible').count()) === 0, '')

  const after = await docNos()
  const createdDoc = after.find(t => !known.includes(t))
  check('列表出现新建的处置单（草稿）', !!createdDoc, '新增=' + (createdDoc || '无'))

  // ---------------------------------------------- 5 清理：删掉这张草稿
  if (createdDoc) {
    const newDocNo = createdDoc
    const newRow = page.locator('.el-table__row', { hasText: newDocNo }).first()
    check('新单状态是「草稿」', flat(await newRow.innerText()).includes('草稿'), flat(await newRow.innerText()).slice(0, 80))
    await newRow.locator('button', { hasText: '删除' }).first().click()
    await page.waitForTimeout(700)
    const box = page.locator('.el-message-box:visible').first()
    check('删除有二次确认', (await box.count()) > 0, '')
    await box.locator('button:has-text("确定")').first().click()
    await page.waitForTimeout(1500)
    check('草稿已删除（列表不再有该单）',
      !(await docNos()).some(t => t.includes(newDocNo)), '')
  }

  // ---------------------------------------------- 6 序列号档案：报废件终态
  await page.goto(BASE + '/base/serials', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  await page.fill('input[placeholder="序列号"]', SCRAP_SN)
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1200)
  const snRow = page.locator('.el-table__row', { hasText: SCRAP_SN }).first()
  const snText = flat(await snRow.innerText())
  check('报废件状态显示「已报废」', snText.includes('已报废'), snText.slice(0, 140))
  check('报废件没有「判定」按钮', (await snRow.locator('button', { hasText: '判定' }).count()) === 0, snText.slice(0, 140))
  check('报废件没有「冻结/解冻」按钮',
    (await snRow.locator('button', { hasText: '冻结' }).count()) === 0
    && (await snRow.locator('button', { hasText: '解冻' }).count()) === 0, snText.slice(0, 140))
  await page.screenshot({ path: 'e2e/m70-04-scrapped-serial.png' })
} finally {
  console.log(`\n===== M70 结果：${pass} 通过 / ${fail} 失败 =====`)
  if (errors.length) {
    console.log('控制台/接口错误：')
    for (const e of [...new Set(errors)].slice(0, 12)) console.log('  - ' + e)
  } else {
    console.log('无接口错误、无 pageerror')
  }
  await browser.close()
  process.exit(fail > 0 || errors.length > 0 ? 1 : 0)
}
