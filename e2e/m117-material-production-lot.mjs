import { chromium } from 'playwright-core'

// M117 浏览器回归（ERP 侧）：物料「生产批量」两参——最小生产量 + 生产舍入倍数
// 设计：yichen-erp/docs/progress-log.md § M117、yichen-mes/docs/mrp-make-lot-sizing-design.md
//
// 这一页容易「看起来对」的三处：
//   1) 列头改成「批量参数」后，是否还残留旧的「采购批量」列（两列并存 = 定宽总和超宽，坑 43/59/177）
//   2) 采购两参与生产两参能否同屏并存——「既买又自制」的过渡期物料四项都有值
//   3) 数值 precision=4，el-input-number 失焦才回写，直接点保存会把旧值存回去
//
// 用 M-MKL-E2E-1（生产 60 / 舍入 10）当只读夹具：改完立刻还原，避免污染 MES 侧 m117 脚本的多产 3 断言。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const CODE = 'M-MKL-E2E-1'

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
const fieldInput = label =>
  page.locator('.el-form-item', { has: page.locator('.el-form-item__label', { hasText: label }) }).locator('input').first()
const rowTextOf = async code => ((await page.locator(rows).filter({ hasText: code }).first().innerText().catch(() => '')) || '').replace(/\s+/g, ' ')
const search = async code => {
  await page.fill('.toolbar input', code)
  await page.click('.toolbar button:has-text("搜索")')
  await page.waitForTimeout(1200)
}
const commitNumber = async () => {
  // el-input-number 失焦才回写
  await page.locator('.el-dialog:visible .el-dialog__title').click()
  await page.waitForTimeout(300)
}

// ---------------------------------------------------------------- 登录
lastStep = 'login'
await page.goto(`${BASE}/login`, { waitUntil: 'networkidle' })
await page.fill('input[placeholder="请输入用户名"]', 'admin')
await page.fill('input[type="password"]', 'admin123')
await page.click('.submit')
await page.waitForURL(u => !String(u).includes('/login'), { timeout: 20000 })
check('登录成功', true)

// ---------------------------------------------------------------- 表头 + 列宽
lastStep = 'headers'
await page.goto(`${BASE}/base/materials`, { waitUntil: 'networkidle' })
await page.waitForSelector(rows, { timeout: 20000 })
const headers = (await page.locator('.el-table__header th .cell').allTextContents()).map(h => h.trim()).filter(Boolean)
check('列头是「批量参数」，且没有旧的「采购批量」',
  headers.includes('批量参数') && !headers.includes('采购批量'), headers.join(' | '))
check('不再单列「最小生产量」/「生产舍入倍数」两列',
  !headers.includes('最小生产量') && !headers.includes('生产舍入倍数'), headers.join(' | '))
const tableBox = await page.locator('.el-table').first().boundingBox()
const lastHead = await page.locator('.el-table__header th .cell', { hasText: '追踪方式' }).first().boundingBox()
check('加了两项参数后「追踪方式」仍在表格可视区内',
  !!lastHead && !!tableBox && lastHead.x + lastHead.width <= tableBox.x + tableBox.width + 1,
  lastHead && tableBox ? `right=${Math.round(lastHead.x + lastHead.width)} tableRight=${Math.round(tableBox.x + tableBox.width)}` : 'no box')
await shot('m117-erp-01-list')

// ---------------------------------------------------------------- 列表展示：生产两参
lastStep = 'list'
await search(CODE)
const rowText = await rowTextOf(CODE)
check('搜索结果命中夹具物料', rowText.includes(CODE), rowText.slice(0, 160))
check('「批量参数」显示「生产 60 / 舍入 10」', rowText.includes('生产 60 / 舍入 10'), rowText.slice(0, 200))
check('未设采购两参的物料不显示「起订」/「整箱」',
  !rowText.includes('起订') && !rowText.includes('整箱'), rowText.slice(0, 200))

// ---------------------------------------------------------------- 编辑回填
lastStep = 'edit-backfill'
await page.locator(rows).filter({ hasText: CODE }).first().locator('button:has-text("编辑")').click()
await page.waitForSelector('.el-dialog:visible', { timeout: 8000 })
const labels = (await page.locator('.el-dialog:visible .el-form-item__label').allTextContents()).map(t => t.trim())
check('表单有「最小生产量」', labels.some(t => t.includes('最小生产量')), labels.join(' | ').slice(0, 200))
check('表单有「生产舍入倍数」', labels.some(t => t.includes('生产舍入倍数')))
const minMake = await fieldInput('最小生产量').inputValue()
const roundVal = await fieldInput('生产舍入倍数').inputValue()
check('编辑回填最小生产量 60', Number(minMake) === 60, minMake)
check('编辑回填生产舍入倍数 10', Number(roundVal) === 10, roundVal)
await shot('m117-erp-02-edit')

// ---------------------------------------------------------------- 改值 → 列表同步
lastStep = 'edit-change'
await fieldInput('生产舍入倍数').fill('12')
await commitNumber()
await page.click('.el-dialog:visible button:has-text("保存")')
await page.waitForTimeout(1500)
check('保存后弹窗关闭', (await page.locator('.el-dialog:visible').count()) === 0)
await search(CODE)
check('改舍入 10→12 后列表显示「舍入 12」', (await rowTextOf(CODE)).includes('舍入 12'), (await rowTextOf(CODE)).slice(0, 200))

// ---------------------------------------------------------------- 负数：前端下限守护
// BaseList 的数值控件是 `el-input-number :min="0"`，用户根本输不进负数——
// 后端 `checkLotParams` 的负数拦截由 MaterialMakeLotTest + 真机 curl 覆盖，浏览器只验「前端不产出负数」。
lastStep = 'negative'
await page.locator(rows).filter({ hasText: CODE }).first().locator('button:has-text("编辑")').click()
await page.waitForSelector('.el-dialog:visible', { timeout: 8000 })
await fieldInput('最小生产量').fill('-5')
await commitNumber()
const clamped = await fieldInput('最小生产量').inputValue()
check('前端输入 -5 被 el-input-number 的 min=0 夹成非负数', Number(clamped) >= 0, `input=${clamped}`)
await shot('m117-erp-03-negative')
await page.locator('.el-dialog:visible button:has-text("取消")').first().click().catch(() => {})
await page.waitForTimeout(600)

// ---------------------------------------------------------------- 还原 60 / 10（不污染 MES 夹具）
lastStep = 'restore'
await search(CODE)
await page.locator(rows).filter({ hasText: CODE }).first().locator('button:has-text("编辑")').click()
await page.waitForSelector('.el-dialog:visible', { timeout: 8000 })
await fieldInput('最小生产量').fill('60')
await fieldInput('生产舍入倍数').fill('10')
await commitNumber()
await page.click('.el-dialog:visible button:has-text("保存")')
await page.waitForTimeout(1500)
await search(CODE)
const restored = await rowTextOf(CODE)
check('还原为「生产 60 / 舍入 10」（供 MES 侧 m117 脚本使用）', restored.includes('生产 60 / 舍入 10'), restored.slice(0, 200))
await shot('m117-erp-04-restored')

// ---------------------------------------------------------------- 收尾
check('无 pageerror / console.error / code!=0', errors.length === 0, errors.slice(0, 3).join(' || '))
await browser.close()
console.log(`\nM117 ERP 浏览器回归：${pass} OK / ${fail} FAIL`)
process.exit(fail ? 1 : 0)
