import { chromium } from 'playwright-core'
import fs from 'node:fs'

// M94 浏览器回归：客户档案批量变更（选中多行 → 改一个字段）
// 设计：yichen-erp/docs/customer-batch-update-design.md §7 / §12
//
// 覆盖：多选列与按钮只在客户页出现 → 未选禁用 → 勾 2 行改账期 → 再提交同值进 unchanged
//       → 非法值（366）被拒且列表不变 → 物料页没有多选列与按钮
//
// 前置：后端 18080 含 M94 端点（mvn -DskipTests clean package 后重启），前端 5173 dev server 在跑。
// 跑法：在仓库根执行 `node e2e/m94-customer-batch-update.mjs`（截图落在 e2e/ 下）。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const SHOT_DIR = 'e2e'
const PREFIX = 'E2E-M94-'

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
  // 批量变更的 10001/10004 是预期内的负向用例，由用例自己断言
  if (u.includes('/customers/batch-update')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 二进制响应 */ }
})

const shot = async name => page.screenshot({ path: `${SHOT_DIR}/${name}.png`, fullPage: true })
const visibleDialog = () => page.locator('.el-dialog:visible').last()
const laterMessages = async () => (await page.locator('.el-message__content').allInnerTexts()).join(' | ')
const batchBtn = () => page.getByRole('button', { name: /批量变更/ }).first()

/**
 * 解析接口响应，**把 16 位以上的整数保留成字符串**（M84 踩过的坑）：
 * 雪花 id 是 19 位，超过 JS 安全整数（2^53），`JSON.parse` 会把它变成
 * `...678000`——再拿这个 id 调批量变更就是「客户不存在」（10004）。
 * 脚本里所有 id 全程按字符串走，后端 `List<Long>` 能直接吃 JSON 字符串。
 */
const SAFE_PARSE_SRC = `(t) => JSON.parse(t.replace(/([:\\[,]\\s*)(\\d{16,})/g, '$1"$2"'))`

/** 清掉上一轮残留的 E2E-M94-* 客户（脚本必须能反复跑） */
async function cleanup() {
  return page.evaluate(async ({ prefix, src }) => {
    const sp = eval(src)
    const token = localStorage.getItem('token')
    const h = { Authorization: `Bearer ${token}` }
    const res = await fetch(`/api/v1/base/customers?pageNum=1&pageSize=200&keyword=${prefix}`, { headers: h })
    const rows = sp(await res.text())?.data?.records ?? []
    let removed = 0
    for (const row of rows) {
      const d = await fetch(`/api/v1/base/customers/${row.id}`, { method: 'DELETE', headers: h })
      if ((await d.json())?.code === 0) removed++
    }
    return removed
  }, { prefix: PREFIX, src: SAFE_PARSE_SRC })
}

/** 用接口造 3 条客户（账期 30、业务员空），返回 id 字符串数组 */
async function seed() {
  return page.evaluate(async ({ prefix, src }) => {
    const sp = eval(src)
    const token = localStorage.getItem('token')
    const h = { Authorization: `Bearer ${token}`, 'Content-Type': 'application/json' }
    const created = []
    for (let i = 1; i <= 3; i++) {
      const res = await fetch('/api/v1/base/customers', {
        method: 'POST',
        headers: h,
        body: JSON.stringify({
          code: `${prefix}${String(i).padStart(2, '0')}`,
          name: `批量变更客户${i}`,
          creditDays: 30,
          creditLimit: 0,
          creditCheck: 'BLOCK',
          creditOverdueDays: 0
        })
      })
      const body = sp(await res.text())
      if (body?.code === 0) created.push(String(body.data.id))
    }
    return created
  }, { prefix: PREFIX, src: SAFE_PARSE_SRC })
}

/** 列表里某编码那一行的某列文本（列按表头名定位，不写死下标） */
async function cellText(code, columnLabel) {
  const headers = await page.locator('.el-table__header th .cell').allInnerTexts()
  const idx = headers.findIndex(h => h.trim() === columnLabel)
  if (idx < 0) return `（表头没有「${columnLabel}」，实际：${headers.join(',')}）`
  const row = page.locator('.el-table__body .el-table__row', { hasText: code }).first()
  return (await row.locator('td').nth(idx).innerText()).trim()
}

/** 勾选前 N 行 */
async function selectRows(n) {
  // 弹窗/遮罩（上一轮失败留下的）会拦掉勾选点击，先确保没有可见弹窗
  await closeVisibleDialog()
  const boxes = page.locator('.el-table__body .el-table__row .el-checkbox')
  for (let i = 0; i < n; i++) {
    const box = boxes.nth(i)
    // 已勾的不再点（再点会取消），上一轮失败留下的选中状态不会把这一轮点成 0 行
    if (!(await box.evaluate(el => el.classList.contains('is-checked')))) await box.click()
    await page.waitForTimeout(150)
  }
}

/** 打开批量弹窗 → 选字段 → 填值 → 点「确定变更」，返回接口响应 JSON */
async function submitBatch(fieldLabel, value) {
  lastStep = `batch:${fieldLabel}=${value}`
  await batchBtn().click()
  await page.waitForTimeout(400)

  const dlg = visibleDialog()
  const title = (await dlg.locator('.el-dialog__title').innerText()).trim()
  check('批量弹窗标题是「批量变更」', title === '批量变更', title)

  // 字段下拉是弹窗里第一个 el-select
  await dlg.locator('.el-select').first().click()
  await page.waitForTimeout(300)
  const option = page.locator('.el-select-dropdown:visible .el-select-dropdown__item', { hasText: fieldLabel }).first()
  await option.click()
  await page.waitForTimeout(300)

  // 值控件：字段是 select 时是第二个 el-select，否则是 el-input
  const selects = dlg.locator('.el-select')
  if (await selects.count() >= 2) {
    await selects.nth(1).click()
    await page.waitForTimeout(300)
    await page.locator('.el-select-dropdown:visible .el-select-dropdown__item', { hasText: value }).first().click()
  } else {
    await dlg.locator('.el-form-item').nth(1).locator('input').fill(String(value))
  }
  await page.waitForTimeout(200)

  const [resp] = await Promise.all([
    page.waitForResponse(r => r.url().includes('/customers/batch-update'), { timeout: 30000 }).catch(() => null),
    dlg.getByRole('button', { name: '确定变更' }).click()
  ])
  await page.waitForTimeout(800)
  return resp ? await resp.json().catch(() => null) : null
}

async function closeVisibleDialog() {
  const btn = page.locator('.el-dialog:visible .el-dialog__headerbtn')
  if (await btn.count()) await btn.last().click({ timeout: 5000 }).catch(() => {})
  await page.waitForTimeout(400)
  if (await page.locator('.el-overlay:visible').count()) {
    await page.keyboard.press('Escape')
    await page.waitForTimeout(400)
  }
}

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  lastStep = 'pre-clean'
  console.log(`（开跑前清理残留 ${await cleanup()} 行）`)
  const created = await seed()
  check('造 3 条客户成功', created.length === 3, String(created.length))

  // ---------------------------------------------------------------- 1. 客户页：多选与按钮
  lastStep = 'customers'
  await page.goto(BASE + '/base/customers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)

  check('客户页有「批量变更」按钮', await batchBtn().count() > 0)
  check('客户页表格有多选列（表头 checkbox）',
    await page.locator('.el-table__header .el-checkbox').count() > 0)
  check('未选中时按钮禁用', await batchBtn().isDisabled())
  await shot('m94-01-customers')

  lastStep = 'select'
  await selectRows(2)
  await page.waitForTimeout(300)
  const btnText = (await batchBtn().innerText()).trim()
  check('勾 2 行后按钮文案带「已选 2」', btnText.includes('已选 2'), btnText)
  check('勾选后按钮可点', !(await batchBtn().isDisabled()))
  await shot('m94-02-selected')

  // ---------------------------------------------------------------- 2. 批量改账期 45
  lastStep = 'batch-45'
  const r1 = await submitBatch('账期', '45')
  check('改账期 45：接口返回 200/业务码 0', r1?.code === 0, JSON.stringify(r1?.data ?? r1))
  check('改账期 45：updated=2、unchanged=0',
    r1?.data?.updated === 2 && r1?.data?.unchanged === 0, JSON.stringify(r1?.data))
  const msg1 = await laterMessages()
  check('提示「已更新 2 个，0 个值未变」', msg1.includes('已更新 2 个，0 个值未变'), msg1)
  await page.waitForTimeout(800)
  check('列表账期列显示 45', (await cellText(`${PREFIX}0`, '账期(天)')).includes('45'),
    await cellText(`${PREFIX}0`, '账期(天)'))
  await shot('m94-03-updated')

  // ---------------------------------------------------------------- 3. 再提交同值：全部 unchanged
  lastStep = 'batch-45-again'
  await selectRows(2)
  const r2 = await submitBatch('账期', '45')
  check('同值再提交：updated=0、unchanged=2',
    r2?.data?.updated === 0 && r2?.data?.unchanged === 2, JSON.stringify(r2?.data))
  const msg2 = await laterMessages()
  check('提示「已更新 0 个，2 个值未变」', msg2.includes('已更新 0 个，2 个值未变'), msg2)
  await shot('m94-04-unchanged')

  // ---------------------------------------------------------------- 4. 非法值 366 被拒
  lastStep = 'batch-366'
  await selectRows(1)
  await batchBtn().click()
  await page.waitForTimeout(400)
  const dlg = visibleDialog()
  await dlg.locator('.el-select').first().click()
  await page.waitForTimeout(300)
  await page.locator('.el-select-dropdown:visible .el-select-dropdown__item', { hasText: '账期' }).first().click()
  await dlg.locator('.el-form-item').nth(1).locator('input').fill('366')
  const [resp366] = await Promise.all([
    page.waitForResponse(r => r.url().includes('/customers/batch-update'), { timeout: 30000 }).catch(() => null),
    dlg.getByRole('button', { name: '确定变更' }).click()
  ])
  await page.waitForTimeout(800)
  const body366 = resp366 ? await resp366.json().catch(() => null) : null
  check('账期 366 被拒（10001）', body366?.code === 10001, JSON.stringify(body366?.message))
  const msg366 = await laterMessages()
  check('错误提示含「0~365」', msg366.includes('0~365'), msg366)
  check('弹窗仍开着（没提交成功）', await page.locator('.el-dialog:visible').count() > 0)
  await shot('m94-05-invalid')
  await closeVisibleDialog()

  await page.reload({ waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('非法值被拒后列表账期仍是 45',
    (await cellText(`${PREFIX}0`, '账期(天)')).includes('45'),
    await cellText(`${PREFIX}0`, '账期(天)'))

  // ---------------------------------------------------------------- 5. 物料页没有批量能力
  lastStep = 'materials'
  await page.goto(BASE + '/base/materials', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('物料页没有「批量变更」按钮', await batchBtn().count() === 0)
  check('物料页表格没有多选列', await page.locator('.el-table__header .el-checkbox').count() === 0)
  await shot('m94-06-materials')

  // ---------------------------------------------------------------- 6. 清理
  lastStep = 'cleanup'
  const removed = await cleanup()
  check('收尾清理 3 条客户', removed === 3, String(removed))
  const left = await page.evaluate(async prefix => {
    const token = localStorage.getItem('token')
    const res = await fetch(`/api/v1/base/customers?pageNum=1&pageSize=200&keyword=${prefix}`,
      { headers: { Authorization: `Bearer ${token}` } })
    return ((await res.json())?.data?.records ?? []).length
  }, PREFIX)
  check('收尾后按前缀查不到客户', left === 0, String(left))
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + (e?.stack || e?.message || e))
  await shot('m94-99-error').catch(() => {})
} finally {
  if (errors.length) {
    console.log('\n页面/接口异常：')
    for (const e of errors.slice(0, 12)) console.log('  - ' + e)
    fail += errors.length
  }
  await browser.close()
  console.log(`\n结果：${pass} OK / ${fail} FAIL`)
  if (fail > 0) process.exitCode = 1
}
