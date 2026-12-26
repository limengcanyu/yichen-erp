import { chromium } from 'playwright-core'

// M104 浏览器回归：采购发票价差（/finance/invoices）
// 设计：yichen-erp/docs/invoice-price-diff-design.md
//
// 这个页面最容易被「看起来对」骗过去的三处：
//   1) 台账没有「价差」列——后端已经落了 price_diff_amount，页面不显示等于没做
//   2) 详情抽屉没有「价差（1404）」——与坑 58 同款：列表显示了、详情漏了
//   3) 开票弹窗没有「少开结清」勾选项——少开结清是价差唯一的负向出口，缺了它用户只能去改入库单
//
// 前置：后端 18080 + 前端 5173，登录 admin/admin123
// 真机数据要求（脚本断言存在，不跳过）：
//   - 进项发票 JX20261226-001 已开票且价差 +5（超开结清）
//   - 红字发票 M104-R1（对应 JX20261226-001）价差 -5

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const DIFF_DOC = 'JX20261226-001'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1200 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 二进制 */ }
})

const shot = name => page.screenshot({ path: `e2e/${name}.png`, fullPage: true })
const ROWS = '.el-table__body .el-table__row'

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1200)
  check('登录成功', true)

  lastStep = 'invoice-page'
  await page.goto(BASE + '/finance/invoices', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  const rowCount = await page.locator(ROWS).count()
  check('发票台账有数据', rowCount > 0, `${rowCount} 行`)

  const heads = (await page.locator('thead').first().innerText()).replace(/\s+/g, ' ')
  check('列头含「价差」', heads.includes('价差'), heads.slice(0, 120))

  // 价差列显示：正数带 +，红字票显示负数
  // 注意：红字票的「原发票」列也含 JX20261226-001，必须按第一列（发票单号）精确匹配，
  // 否则 first() 会抓到红字行，断言「+5」永远失败
  const diffRow = page.locator(ROWS)
    .filter({ has: page.locator('td:nth-child(1)').getByText(DIFF_DOC, { exact: true }) })
    .first()
  const rowExists = (await diffRow.count()) > 0
  check('能找到已结清价差的发票 ' + DIFF_DOC, rowExists)
  if (rowExists) {
    const text = (await diffRow.innerText()).replace(/\s+/g, ' ')
    check('价差列显示 +¥5', /\+\s*¥\s*5\.00/.test(text), text.slice(0, 160))
  }

  // 详情抽屉：列表有、详情也必须有（坑 58）
  lastStep = 'detail'
  if (rowExists) {
    await diffRow.locator('button').filter({ hasText: '详情' }).first().click()
    await page.waitForTimeout(1000)
    const drawer = page.locator('.el-drawer').first()
    check('详情抽屉打开', await drawer.isVisible())
    const drawerText = (await drawer.innerText()).replace(/\s+/g, ' ')
    check('详情含「价差（1404）」', drawerText.includes('价差（1404）'), drawerText.slice(0, 160))
    check('详情显示超支 +¥5.00', /超支\s*\+?\s*¥\s*5\.00/.test(drawerText), drawerText.slice(0, 200))
    await shot('m104-01-detail')
    await page.keyboard.press('Escape')
    await page.waitForTimeout(600)
  }

  // 开票弹窗：进项草稿票才有「少开结清」入口，用新建草稿验一次
  lastStep = 'issue-dialog'
  const createDraft = await page.evaluate(async () => {
    const token = localStorage.getItem('token') || sessionStorage.getItem('token')
    const headers = { 'Content-Type': 'application/json' }
    if (token) headers.Authorization = 'Bearer ' + token
    const list = await fetch('/api/v1/finance/payables?pageNum=1&pageSize=50&status=OPEN', { headers }).then(r => r.json())
    const ap = (list.data?.records || []).find(x => Number(x.amount) > Number(x.invoicedAmount || 0))
    if (!ap) return { error: '没有可开票的应付单' }
    const created = await fetch('/api/v1/finance/invoices', {
      method: 'POST', headers,
      body: JSON.stringify({ invoiceType: 'INPUT', targetId: ap.id, amount: 1, remark: 'M104 e2e 草稿' })
    }).then(r => r.json())
    return { id: created.data?.id, docNo: created.data?.docNo, code: created.code, message: created.message }
  })
  check('能建一张进项草稿票', !!createDraft.id, JSON.stringify(createDraft).slice(0, 160))
  if (createDraft.id) {
    await page.reload({ waitUntil: 'networkidle' })
    await page.waitForTimeout(1500)
    const draftRow = page.locator(ROWS).filter({ hasText: createDraft.docNo }).first()
    if ((await draftRow.count()) > 0) {
      await draftRow.locator('button').filter({ hasText: '开票' }).first().click()
      await page.waitForTimeout(900)
      const dialog = page.locator('.el-dialog').filter({ hasText: '发票开票' }).first()
      check('开票弹窗打开', await dialog.isVisible())
      const dialogText = (await dialog.innerText()).replace(/\s+/g, ' ')
      check('弹窗含「少开结清」', dialogText.includes('少开结清'), dialogText.slice(0, 160))
      await shot('m104-02-issue-dialog')
      // 勾选后应出现提示条
      await dialog.locator('.el-checkbox').first().click()
      await page.waitForTimeout(500)
      const alertText = (await dialog.innerText()).replace(/\s+/g, ' ')
      check('勾选后提示 1404 口径', alertText.includes('1404'), alertText.slice(0, 200))
      await page.keyboard.press('Escape')
    } else {
      check('草稿票出现在台账', false, createDraft.docNo)
    }
  }

  await shot('m104-03-ledger')
} finally {
  await browser.close()
}

console.log(`\n${pass} OK / ${fail} FAIL / ${errors.length} errors`)
errors.slice(0, 8).forEach(e => console.log('  ! ' + e))
if (fail > 0 || errors.length > 0) process.exit(1)
