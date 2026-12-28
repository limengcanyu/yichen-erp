import { chromium } from 'playwright-core'

// M114 浏览器回归：物料采购批量参数（最小起订量 + 整箱倍数）
// 设计：yichen-erp/docs/material-purchase-lot-design.md
//
// 这一页容易「看起来对」的四处：
//   1) 两列定宽各占 110px 会把「追踪方式」挤出可视区（坑 43/59）——所以合成一列「采购批量」
//   2) 表单默认 precision=2，若把 precision 写死会把 MOQ/倍数的小数位截掉
//   3) 编辑回填靠 row 数据，若列表接口不返回新字段，编辑弹窗就是空的（M114 显式断言）
//   4) 未设置时显示空而不是「—」，用户分不清「没设」和「设了 0」
//
// 前置：后端 18080 + 前端 5173，登录 admin/admin123

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const CODE = 'M-LOT-E2E-1' // 每轮先删后建，保证幂等

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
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
  } catch { /* 二进制 / 非 JSON */ }
})

const shot = name => page.screenshot({ path: `e2e/${name}.png`, fullPage: true })
const rows = '.el-table__body .el-table__row'
/** 按表单标签取输入框（BaseList 的 el-form-item label-width=100px，标签文字含必填星号） */
const fieldInput = label =>
  page.locator('.el-form-item', { has: page.locator('.el-form-item__label', { hasText: label }) }).locator('input').first()

// ---------------------------------------------------------------- 登录
lastStep = 'login'
await page.goto(`${BASE}/login`, { waitUntil: 'networkidle' })
await page.fill('input[placeholder="请输入用户名"]', 'admin')
await page.fill('input[type="password"]', 'admin123')
await page.click('.submit')
await page.waitForURL(u => !String(u).includes('/login'), { timeout: 20000 })
check('登录成功', true)

// ---------------------------------------------------------------- 表头：一列「采购批量」
lastStep = 'headers'
await page.goto(`${BASE}/base/materials`, { waitUntil: 'networkidle' })
await page.waitForSelector(rows, { timeout: 20000 })
const headers = await page.locator('.el-table__header th .cell').allTextContents()
const headText = headers.map(h => h.trim()).filter(Boolean)
// M117 后这一列同时承载采购两参与生产两参，列头改成「批量参数」；
// 断言写成「新列名在 + 旧列名不在」，防止新旧两列并存（坑 177 同款）。
check('表头有「批量参数」一列且没有旧的「采购批量」',
  headText.includes('批量参数') && !headText.includes('采购批量'), headText.join(' | '))
check('不再单列「最小起订量」', !headText.includes('最小起订量'))
check('不再单列「整箱倍数」', !headText.includes('整箱倍数'))
// 坑 43/59：定宽列总和不能把最后一列挤出可视区
const tableBox = await page.locator('.el-table').first().boundingBox()
const lastHead = await page.locator('.el-table__header th .cell', { hasText: '追踪方式' }).first().boundingBox()
check('「追踪方式」仍在表格可视区内', !!lastHead && !!tableBox && lastHead.x + lastHead.width <= tableBox.x + tableBox.width + 1,
  lastHead && tableBox ? `right=${Math.round(lastHead.x + lastHead.width)} tableRight=${Math.round(tableBox.x + tableBox.width)}` : 'no box')

// ---------------------------------------------------------------- 先清理同名物料
lastStep = 'cleanup'
await page.fill('.toolbar input', CODE)
await page.click('.toolbar button:has-text("搜索")')
await page.waitForTimeout(1200)
for (let i = 0; i < 5; i++) {
  const target = page.locator(rows).filter({ hasText: CODE }).first()
  if (!(await target.count())) break
  page.once('dialog', d => d.accept())
  await target.locator('button:has-text("删除")').click()
  const confirm = page.locator('.el-message-box__btns button:has-text("确定")').first()
  if (await confirm.count()) await confirm.click()
  await page.waitForTimeout(1000)
}

// ---------------------------------------------------------------- 新建：填两个批量参数
lastStep = 'create'
await page.click('.toolbar button:has-text("新建")')
await page.waitForSelector('.el-dialog:visible', { timeout: 8000 })
const labels = await page.locator('.el-dialog:visible .el-form-item__label').allTextContents()
check('表单有「最小起订量」', labels.some(t => t.includes('最小起订量')), labels.join(' | ').slice(0, 160))
check('表单有「整箱倍数」', labels.some(t => t.includes('整箱倍数')))
await fieldInput('物料编码').fill(CODE)
await fieldInput('物料名称').fill('批量参数回归物料')
await fieldInput('最小起订量').fill('500')
await fieldInput('整箱倍数').fill('300')
// 数值列 precision=4 时 el-input-number 失焦才回写，点一下标题区
await page.locator('.el-dialog:visible .el-dialog__title').click()
await page.waitForTimeout(300)
await page.click('.el-dialog:visible button:has-text("保存")')
await page.waitForTimeout(1500)
check('新建弹窗已关闭', (await page.locator('.el-dialog:visible').count()) === 0)
await shot('m114-01-create')

// ---------------------------------------------------------------- 列表：合成一列显示「起订 500 / 整箱 300」
lastStep = 'list'
await page.fill('.toolbar input', CODE)
await page.click('.toolbar button:has-text("搜索")')
await page.waitForTimeout(1200)
const row = page.locator(rows).filter({ hasText: CODE }).first()
check('搜索结果命中新物料', (await row.count()) === 1)
const rowText = ((await row.innerText().catch(() => '')) || '').replace(/\s+/g, ' ')
check('「采购批量」显示「起订 500 / 整箱 300」', rowText.includes('起订 500 / 整箱 300'), rowText.slice(0, 200))
await shot('m114-02-list')

// ---------------------------------------------------------------- 编辑回填
lastStep = 'edit'
await row.locator('button:has-text("编辑")').click()
await page.waitForSelector('.el-dialog:visible', { timeout: 8000 })
const moqVal = await fieldInput('最小起订量').inputValue()
const multVal = await fieldInput('整箱倍数').inputValue()
check('编辑回填最小起订量 500', Number(moqVal) === 500, moqVal)
check('编辑回填整箱倍数 300', Number(multVal) === 300, multVal)
await shot('m114-03-edit')
// 改倍数 300 → 120，确认能存
await fieldInput('整箱倍数').fill('120')
await page.locator('.el-dialog:visible .el-dialog__title').click()
await page.waitForTimeout(300)
await page.click('.el-dialog:visible button:has-text("保存")')
await page.waitForTimeout(1500)
await page.click('.toolbar button:has-text("搜索")')
await page.waitForTimeout(1200)
const rowText2 = ((await page.locator(rows).filter({ hasText: CODE }).first().innerText().catch(() => '')) || '').replace(/\s+/g, ' ')
check('改倍数后显示「起订 500 / 整箱 120」', rowText2.includes('起订 500 / 整箱 120'), rowText2.slice(0, 200))

// ---------------------------------------------------------------- 未设置显示「—」（两条都为 0 才该是 —）
lastStep = 'dash'
// 从接口挑一个「两列都是 0」的真实物料，避免拿刚造的数据自证
const login = await fetch('http://127.0.0.1:18080/api/v1/auth/login', {
  method: 'POST', headers: { 'Content-Type': 'application/json' },
  body: JSON.stringify({ username: 'admin', password: 'admin123' })
}).then(r => r.json())
const apiToken = login?.data?.token
const flat = await fetch('http://127.0.0.1:18080/api/v1/base/materials?pageNum=1&pageSize=200', {
  headers: { Authorization: `Bearer ${apiToken}` }
}).then(r => r.json())
// M117 后该列展示四项（起订/整箱/最小生产/舍入），只有四项全为 0 才显示「—」
const zero = (flat?.data?.records || []).find(m => !Number(m.minOrderQty) && !Number(m.orderMultiple)
  && !Number(m.minProductionQty) && !Number(m.productionRounding) && m.code !== CODE)
check('接口里存在四项都为 0 的物料（用于验证 — 显示）', !!zero, zero ? zero.code : 'none')
if (zero) {
  await page.fill('.toolbar input', zero.code)
  await page.click('.toolbar button:has-text("搜索")')
  await page.waitForTimeout(1200)
  const zeroRow = page.locator(rows).filter({ hasText: zero.code }).first()
  const lotCell = ((await zeroRow.locator('td').nth(8).innerText().catch(() => '')) || '').trim()
  check(`未设批量的物料「采购批量」显示 —（${zero.code}）`, lotCell === '—', `cell="${lotCell}"`)
}
await shot('m114-04-dash')

// ---------------------------------------------------------------- 收尾
const realErrors = errors.filter(e => !e.includes('favicon') && !e.includes('ResizeObserver'))
check('无 pageerror / console.error / 接口 code≠0', realErrors.length === 0, realErrors.slice(0, 3).join(' || '))

await browser.close()
console.log(`\nM114 浏览器回归：${pass} OK / ${fail} FAIL`)
process.exit(fail === 0 ? 0 : 1)
