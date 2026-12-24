import { chromium } from 'playwright-core'

// M49 采购报价单浏览器回归：侧栏入口、列表列、两个布尔筛选、比价抽屉（validOnly 差异 + 最低价置顶）、
// 新建（折扣算法 / 交期留空）、详情抽屉、转采购订单、采购订单页「来源报价」列
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const SUPPLIER = process.env.M49_SUPPLIER || 'SUP-001'
const MATERIAL = process.env.M49_MATERIAL || 'MAT-001'
const CONVERTED_NO = process.env.M49_CONVERTED || 'PQ20261222-001'  // 真机已转单
const EXPIRED_NO = process.env.M49_EXPIRED || 'PQ20261222-003'      // 真机已过期 7 天
const TO_CONVERT_NO = process.env.M49_TO_CONVERT || 'PQ20261222-002' // 真机已批准、待转单

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1150 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  if (!r.url().includes('/api/')) return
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

  // ---------------------------------------------- 1 侧栏入口（坑 49：权限行 / 路由 / 手写菜单三处齐改）
  await page.locator('.side-menu').getByText('采购管理').first().click()
  await page.waitForTimeout(900)
  const sidebar = (await page.locator('.side-menu').innerText()).replace(/\s+/g, ' ')
  check('侧栏有「采购报价单」入口', sidebar.includes('采购报价单'), sidebar.slice(0, 220))

  // ---------------------------------------------- 2 列表列
  await page.goto(BASE + '/purchase/quotations', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)
  const header = await headerText()
  for (const col of ['单据号', '供应商', '报价日期', '有效期至', '总金额', '状态', '转成订单', '操作']) {
    check(`表头有「${col}」`, header.includes(col), header.slice(0, 240))
  }
  let text = await tableText()
  check('列表显示供应商名称而非 ID', text.includes('鑫达五金厂'), text.slice(0, 200))
  check('已转单行显示转成的采购订单号', new RegExp('PO\\d{8}-\\d{3}').test(text), text.slice(0, 220))
  check('已转单状态显示「已转订单」', text.includes('已转订单'), '')
  check('过期单带「过期 N 天」标签', /过期\s*\d+\s*天/.test(text), text.slice(0, 260))
  check('未填有效期显示「长期有效」', text.includes('长期有效'), text.slice(0, 260))

  // ---------------------------------------------- 3 只看未结
  await page.locator('.el-checkbox', { hasText: '只看未结' }).click()
  await page.waitForTimeout(1400)
  text = await tableText()
  check('「只看未结」筛掉已转订单', !text.includes(CONVERTED_NO), text.slice(0, 160))
  await page.locator('.el-checkbox', { hasText: '只看未结' }).click()
  await page.waitForTimeout(1200)

  // ---------------------------------------------- 4 只看已过期
  await page.locator('.el-checkbox', { hasText: '只看已过期' }).click()
  await page.waitForTimeout(1400)
  text = await tableText()
  check('「只看已过期」只剩过期单', text.includes(EXPIRED_NO) && !text.includes(CONVERTED_NO), text.slice(0, 220))
  await page.locator('.el-checkbox', { hasText: '只看已过期' }).click()
  await page.waitForTimeout(1200)

  // ---------------------------------------------- 5 比价抽屉（M49 的核心价值点）
  await page.getByRole('button', { name: '比价' }).click()
  await page.waitForTimeout(1200)
  const compare = page.locator('.el-drawer:visible').first()
  let cText = (await compare.innerText()).replace(/\s+/g, ' ')
  check('比价抽屉打开且有说明文案', cText.includes('已批准且未过期') || cText.includes('比价'), cText.slice(0, 220))
  await compare.locator('.el-select').first().click()
  await page.waitForTimeout(700)
  await pickVisibleOption(MATERIAL)
  await page.waitForTimeout(500)
  await compare.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1600)
  let cRows = compare.locator('.el-table__body tbody tr')
  const approvedRows = await cRows.count()
  check('比价默认返回已批准的多家报价（过期/已转单被排除）', approvedRows >= 2, `rows=${approvedRows}`)
  const firstRow = (await cRows.first().innerText()).replace(/\s+/g, ' ')
  check('比价按折后单价升序，首行是最低价', /20\.9/.test(firstRow), firstRow.slice(0, 200))
  check('比价首行标绿（best-price）', (await cRows.first().locator('.best-price').count()) > 0, '')
  check('比价行显示供应商名', /端到端供应商|鑫达五金厂|分析测试供应商/.test(firstRow), firstRow.slice(0, 200))
  await page.screenshot({ path: '/tmp/m49-compare.png' })

  // 勾「含未审批」→ 行数增加（多出草稿单）
  await compare.locator('.el-checkbox', { hasText: '含未审批' }).click()
  await page.waitForTimeout(1700)
  cRows = compare.locator('.el-table__body tbody tr')
  const allRows = await cRows.count()
  check('「含未审批」后行数增加（草稿参与比价）', allRows > approvedRows, `${approvedRows} → ${allRows}`)
  const allText = (await compare.locator('.el-table__body').innerText()).replace(/\s+/g, ' ')
  check('「含未审批」结果里能看到草稿状态', allText.includes('草稿'), allText.slice(0, 260))
  await page.keyboard.press('Escape')
  await page.waitForTimeout(800)

  // ---------------------------------------------- 6 详情抽屉（过期那张）
  await rowOf(EXPIRED_NO).getByText('详情').click()
  await page.waitForTimeout(1600)
  const drawer = page.locator('.el-drawer:visible').first()
  const dText = (await drawer.innerText()).replace(/\s+/g, ' ')
  check('详情抽屉打开', dText.includes(EXPIRED_NO), dText.slice(0, 120))
  check('抽屉显示供应商名', dText.includes('分析测试供应商'), dText.slice(0, 220))
  check('抽屉显示「已过期 N 天」', /已过期\s*\d+\s*天/.test(dText), dText.slice(0, 300))
  check('抽屉明细有「折后价」列', dText.includes('折后价'), '')
  check('明细交期为空时显示「按提前期」', dText.includes('按提前期'), dText.slice(0, 400))
  check('过期单抽屉不出现「转采购订单」按钮', (await drawer.getByRole('button', { name: '转采购订单', exact: true }).count()) === 0, '过期即禁止转单')
  await page.screenshot({ path: '/tmp/m49-detail.png' })
  await page.keyboard.press('Escape')
  await page.waitForTimeout(800)

  // ---------------------------------------------- 7 新建：供应商 + 折扣算法 + 交期留空
  await page.getByRole('button', { name: '新建报价单' }).click()
  await page.waitForTimeout(1400)
  const form = page.locator('.el-dialog:visible').first()
  let fText = (await form.innerText()).replace(/\s+/g, ' ')
  check('表单说明「过期不允许提交、不允许转单」', fText.includes('不允许提交'), '')
  check('表单说明「同物料可分多行不同交期」', fText.includes('不同交期'), '')
  await form.locator('.el-select').first().click()
  await page.waitForTimeout(700)
  await pickVisibleOption(SUPPLIER)
  await page.waitForTimeout(600)

  const itemRow = form.locator('.el-table__body tbody tr').first()
  await itemRow.locator('.el-select').first().click()
  await page.waitForTimeout(700)
  await pickVisibleOption('MAT-002')
  await page.waitForTimeout(900)
  const nums = itemRow.locator('.el-input-number input')
  await nums.nth(0).fill('3'); await nums.nth(0).blur()
  await nums.nth(1).fill('40'); await nums.nth(1).blur()
  await nums.nth(2).fill('12.5'); await nums.nth(2).blur()
  await page.waitForTimeout(1200)
  const lineText = (await itemRow.innerText()).replace(/\s+/g, ' ')
  check('折后单价算为 35.0000', /35(\.0+)?/.test(lineText), lineText.slice(0, 200))
  check('行金额算为 105.00', /105(\.00)?/.test(lineText), lineText.slice(0, 200))
  await page.screenshot({ path: '/tmp/m49-form.png' })
  await form.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(2400)
  check('保存成功提示', (await page.locator('.el-message--success').count()) > 0, '')
  text = await tableText()
  const newNo = (text.match(/PQ\d{8}-\d{3}/g) || [])
    .filter(n => n !== CONVERTED_NO && n !== EXPIRED_NO && n !== TO_CONVERT_NO)[0]
  check('列表出现新建的报价单', !!newNo, newNo || text.slice(0, 240))
  check('新单金额 ¥105.00', text.includes('105.00'), text.slice(0, 240))

  // ---------------------------------------------- 8 提交 → 批准 → 转采购订单
  await rowOf(newNo).getByText('提交').click()
  await page.waitForTimeout(1900)
  check('提交后状态「已提交」', (await rowOf(newNo).locator('.el-tag').first().innerText()).includes('已提交'), '')
  await rowOf(newNo).getByText('批准').click()
  await page.waitForTimeout(1900)
  check('批准后状态「已批准」', (await rowOf(newNo).locator('.el-tag').first().innerText()).includes('已批准'), '')

  await rowOf(newNo).getByText('转订单').click()
  await page.waitForTimeout(1300)
  const confirmBox = page.locator('.el-message-box:visible').first()
  const cBoxText = (await confirmBox.innerText()).replace(/\s+/g, ' ')
  check('转单确认框显示报价单号', cBoxText.includes(newNo), cBoxText.slice(0, 200))
  check('确认框说明「生成草稿采购订单」', /草稿/.test(cBoxText), cBoxText.slice(0, 220))
  await confirmBox.getByRole('button', { name: /确认转单|确定/ }).click()
  await page.waitForTimeout(2600)
  check('转单成功提示', (await page.locator('.el-message--success').count()) > 0, '')
  await page.waitForTimeout(1200)
  const newRowText = (await rowOf(newNo).innerText()).replace(/\s+/g, ' ')
  check('转单后状态「已转订单」', newRowText.includes('已转订单'), newRowText.slice(0, 200))
  const orderNo = (newRowText.match(/PO\d{8}-\d{3}/) || [])[0]
  check('「转成订单」列回填采购订单号', !!orderNo, orderNo || newRowText.slice(0, 220))
  check('已转单后不再显示「转订单」按钮',
    (await rowOf(newNo).getByRole('button', { name: '转订单', exact: true }).count()) === 0,
    '状态标签「已转订单」含子串，必须 exact 匹配')
  await page.screenshot({ path: '/tmp/m49-list.png' })

  // ---------------------------------------------- 9 采购订单页「来源报价」列
  await page.goto(BASE + '/purchase/orders', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)
  const oHeader = (await page.locator('.el-table__header').first().innerText()).replace(/\s+/g, ' ')
  check('采购订单表头有「来源报价」列', oHeader.includes('来源报价'), oHeader.slice(0, 300))
  const oText = (await page.locator('.el-table__body').first().innerText()).replace(/\s+/g, ' ')
  check('订单列表显示来源报价单号', oText.includes(newNo), oText.slice(0, 300))
  check('报价转来的订单金额 ¥105.00', oText.includes('105.00'), oText.slice(0, 300))
  await page.screenshot({ path: '/tmp/m49-order-source.png' })

  // ---------------------------------------------- 10 无异常
  check('无接口错误与 JS 报错', errors.length === 0, errors.slice(0, 3).join(' | '))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
  await page.screenshot({ path: '/tmp/m49-error.png' })
} finally {
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
