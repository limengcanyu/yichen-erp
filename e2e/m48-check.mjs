import { chromium } from 'playwright-core'

// M48 销售报价单浏览器回归：侧栏入口、列表 9 列、两个布尔筛选、新建（折扣算法 + 信用软提示）、
// 提交 → 批准 → 转订单 → 二次转单不可用、详情抽屉、订单页「来源报价」列
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const CUSTOMER = process.env.M48_CUSTOMER || 'CUS-AN'
const CUSTOMER_NAME = process.env.M48_CUSTOMER_NAME || '分析测试客户'
const MATERIAL = process.env.M48_MATERIAL || 'MAT-001'
const SEED_NO = process.env.M48_SEED || 'SQ20261222-001'   // 真机已转单的那张
const EXPIRED_NO = process.env.M48_EXPIRED || 'SQ20261222-002' // 真机已过期的草稿

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1150 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  if (!r.url().includes('/api/')) return
  // 预期内的失败请求：过期单提交、非法入参（脚本不主动造），只记非预期
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 60)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const tableText = async (n = 0) => (await page.locator('.el-table__body').nth(n).innerText()).replace(/\s+/g, ' ')
const headerText = async (n = 0) => (await page.locator('.el-table__header').nth(n).innerText()).replace(/\s+/g, ' ')
const dialogText = async () => (await page.locator('.el-dialog:visible').first().innerText()).replace(/\s+/g, ' ')
/** Element Plus 下拉渲染到 body，页面上会同时挂多个；只取可见的（坑 33） */
const pickVisibleOption = async (label) => {
  const items = page.locator('.el-select-dropdown__item:visible')
  await items.first().waitFor({ timeout: 8000 })
  await items.filter({ hasText: label }).first().click()
}
const rowOf = (docNo) => page.locator('.el-table__body tbody tr').filter({ hasText: docNo }).first()

try {
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1200)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---------------------------------------------- 1 侧栏入口（坑 49：三处都要改）
  await page.locator('.side-menu').getByText('销售管理').first().click()
  await page.waitForTimeout(900)
  const sidebar = (await page.locator('.side-menu').innerText()).replace(/\s+/g, ' ')
  check('侧栏有「销售报价单」入口', sidebar.includes('销售报价单'), sidebar.slice(0, 200))

  // ---------------------------------------------- 2 列表列
  await page.goto(BASE + '/sales/quotations', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const header = await headerText()
  for (const col of ['单据号', '报价日期', '有效期至', '客户', '总金额', '状态', '转成订单', '备注', '操作']) {
    check(`表头有「${col}」`, header.includes(col), header.slice(0, 220))
  }
  let text = await tableText()
  check('列表有已转单的报价单', text.includes(SEED_NO), text.slice(0, 160))
  check('已转单行显示转成的订单号', /SO\d{8}-\d{3}/.test(text), text.slice(0, 200))
  check('已转单状态显示「已转订单」', text.includes('已转订单'), '')
  check('过期草稿带「过期 N 天」标签', new RegExp('过期\\s*\\d+\\s*天').test(text), text.slice(0, 240))

  // ---------------------------------------------- 3 只看未结
  await page.locator('.el-checkbox', { hasText: '只看未结' }).click()
  await page.waitForTimeout(1300)
  text = await tableText()
  check('「只看未结」筛掉已转订单', !text.includes(SEED_NO), text.slice(0, 160))
  await page.locator('.el-checkbox', { hasText: '只看未结' }).click()
  await page.waitForTimeout(1200)

  // ---------------------------------------------- 4 只看已过期
  await page.locator('.el-checkbox', { hasText: '只看已过期' }).click()
  await page.waitForTimeout(1300)
  text = await tableText()
  check('「只看已过期」只剩过期单', text.includes(EXPIRED_NO) && !text.includes(SEED_NO), text.slice(0, 200))
  await page.locator('.el-checkbox', { hasText: '只看已过期' }).click()
  await page.waitForTimeout(1200)

  // ---------------------------------------------- 5 详情抽屉（已转单那张）
  await rowOf(SEED_NO).getByText('详情').click()
  await page.waitForTimeout(1600)
  const drawer = page.locator('.el-drawer:visible').first()
  let dText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('详情抽屉打开', dText.includes(SEED_NO), dText.slice(0, 120))
  check('抽屉显示客户名', dText.includes(CUSTOMER_NAME) || dText.includes(CUSTOMER), dText.slice(0, 200))
  check('抽屉有「已转为销售订单」提示', /已转为销售订单|转成订单/.test(dText), dText.slice(0, 400))
  check('抽屉显示转单号', /SO\d{8}-\d{3}/.test(dText), dText.slice(0, 400))
  check('抽屉明细有折扣列', dText.includes('折后价') || dText.includes('折扣'), '')
  await page.screenshot({ path: '/tmp/m48-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(800)

  // ---------------------------------------------- 6 新建：折扣算法 + 信用软提示
  await page.getByRole('button', { name: '新建报价单' }).click()
  await page.waitForTimeout(1400)
  const form = page.locator('.el-dialog:visible').first()
  const formSelects = form.locator('.el-select')
  await formSelects.first().click()
  await page.waitForTimeout(700)
  await pickVisibleOption(CUSTOMER)
  await page.waitForTimeout(2000)
  let fText = (await form.innerText()).replace(/\s+/g, ' ')
  check('选客户后出现信用提示条', fText.includes('额度') && fText.includes('已占'), fText.slice(0, 300))
  check('信用条明确「报价不占用信用额度」', fText.includes('报价不占用信用额度'), fText.slice(0, 400))
  check('表单说明「过期不允许提交、不允许转单」', fText.includes('不允许提交'), '')

  // 明细第一行：物料 / 数量 4 / 原价 25 / 折扣 10
  const itemRow = form.locator('.el-table__body tbody tr').first()
  await itemRow.locator('.el-select').first().click()
  await page.waitForTimeout(700)
  await pickVisibleOption(MATERIAL)
  await page.waitForTimeout(900)
  const nums = itemRow.locator('.el-input-number input')
  await nums.nth(0).fill('4'); await nums.nth(0).blur()
  await nums.nth(1).fill('25'); await nums.nth(1).blur()
  await nums.nth(2).fill('10'); await nums.nth(2).blur()
  await page.waitForTimeout(1200)
  const lineText = (await itemRow.innerText()).replace(/\s+/g, ' ')
  check('折后单价自动算为 22.5000', /22\.5/.test(lineText), lineText.slice(0, 200))
  check('行金额算为 90.00', /90(\.00)?/.test(lineText), lineText.slice(0, 200))
  await page.screenshot({ path: '/tmp/m48-form.png' })

  await form.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(2200)
  check('保存成功提示', (await page.locator('.el-message--success').count()) > 0, '')
  text = await tableText()
  const newNo = (text.match(/SQ\d{8}-\d{3}/g) || []).filter(n => n !== SEED_NO && n !== EXPIRED_NO)[0]
  check('列表出现新建的报价单', !!newNo, newNo || text.slice(0, 200))
  check('新单金额 ¥90.00', text.includes('90.00'), '')
  check('未填有效期显示「长期有效」', text.includes('长期有效'), text.slice(0, 240))

  // ---------------------------------------------- 7 提交 → 批准 → 转订单
  await rowOf(newNo).getByText('提交').click()
  await page.waitForTimeout(1800)
  text = await tableText()
  check('提交后状态「已提交」', rowOf(newNo).locator('.el-tag').first().innerText().then(t => t.includes('已提交')), '')

  await rowOf(newNo).getByText('批准').click()
  await page.waitForTimeout(1800)
  check('批准后状态「已批准」', (await rowOf(newNo).locator('.el-tag').first().innerText()).includes('已批准'), '')

  await rowOf(newNo).getByText('转订单').click()
  await page.waitForTimeout(1200)
  const confirmBox = page.locator('.el-message-box:visible').first()
  const cText = (await confirmBox.innerText()).replace(/\s+/g, ' ')
  check('转单确认框出现并显示报价单号', cText.includes(newNo), cText.slice(0, 200))
  check('确认框说明生成草稿订单', /草稿/.test(cText), cText.slice(0, 200))
  await confirmBox.getByRole('button', { name: /确认转单|确定/ }).click()
  await page.waitForTimeout(2400)
  check('转单成功提示', (await page.locator('.el-message--success').count()) > 0, '')
  await page.waitForTimeout(1200)
  const newRowText = (await rowOf(newNo).innerText()).replace(/\s+/g, ' ')
  check('转单后状态「已转订单」', newRowText.includes('已转订单'), newRowText.slice(0, 200))
  const orderNo = (newRowText.match(/SO\d{8}-\d{3}/) || [])[0]
  check('转成订单列回填订单号', !!orderNo, orderNo || newRowText.slice(0, 200))
  check('已转单后不再显示「转订单」按钮', (await rowOf(newNo).getByRole('button', { name: '转订单', exact: true }).count()) === 0, '状态标签「已转订单」含子串，必须用 exact 匹配')
  await page.screenshot({ path: '/tmp/m48-converted.png' })

  // ---------------------------------------------- 8 订单页来源报价列
  await page.goto(BASE + '/sales/orders', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2000)
  const oHeader = (await page.locator('.el-table__header').first().innerText()).replace(/\s+/g, ' ')
  check('订单页表头有「来源报价」列', oHeader.includes('来源报价'), oHeader.slice(0, 260))
  const oText = (await page.locator('.el-table__body').first().innerText()).replace(/\s+/g, ' ')
  check('订单列表显示来源报价单号', oText.includes(newNo), oText.slice(0, 260))
  check('报价转来的订单金额 ¥90.00', oText.includes('90.00'), '')
  await page.screenshot({ path: '/tmp/m48-order-source.png' })

  // ---------------------------------------------- 9 无异常
  check('无接口错误与 JS 报错', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
  await page.screenshot({ path: '/tmp/m48-error.png' })
} finally {
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
