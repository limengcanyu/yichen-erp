import { chromium } from 'playwright-core'
import fs from 'node:fs'
import { execSync } from 'node:child_process'

// M93 浏览器回归：主数据 Excel 导入（物料 / 客户 / 供应商三页）
// 设计：yichen-erp/docs/master-data-import-design.md §7 / §12
//
// 覆盖：按钮权限渲染 → 下载模板 → 行级错误（文件内重复 / 缺必填 / 负价）→
//       文件级错误（缺必需列）→ 仅校验通过 → 真导入 → 二次导入报重复 → 列表可见
//
// 前置：后端 18080 必须是含 M93 端点的版本（mvn -DskipTests clean package 后重启），
//       前端 5173 dev server 在跑。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const XLSX_DIR = '/tmp/m93'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

// 生成本轮要上传的 xlsx（手写最小 SpreadsheetML，不引第三方库）
execSync(`python3 e2e/m93-make-xlsx.py ${XLSX_DIR}`, { stdio: 'ignore', cwd: process.cwd() })
const OK_XLSX = `${XLSX_DIR}/m93-material-ok.xlsx`
const BAD_XLSX = `${XLSX_DIR}/m93-material-bad.xlsx`
const NOCOL_XLSX = `${XLSX_DIR}/m93-material-nocol.xlsx`
const SUP_XLSX = `${XLSX_DIR}/m93-supplier-ok.xlsx`
for (const f of [OK_XLSX, BAD_XLSX, NOCOL_XLSX, SUP_XLSX]) {
  if (!fs.existsSync(f)) throw new Error('缺少测试文件：' + f)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1200 }, acceptDownloads: true })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  if (/\/base\/(materials|customers|suppliers)\/(import|import-template)/.test(u)) return // 导入端点的业务错误由用例自己断言
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 模板下载是二进制 */ }
})

/** 当前可见的那个导入弹窗（Element Plus 关闭后仍留在 DOM，必须按 :visible 取） */
const dialog = () => page.locator('.el-dialog:visible').last()

/** 关掉当前可见的导入弹窗（Element Plus 的弹窗关闭后仍留在 DOM，遮罩会挡住下一次点击） */
async function closeImport() {
  const open = page.locator('.el-dialog:visible .el-dialog__headerbtn')
  if (await open.count()) {
    await open.last().click({ timeout: 5000 }).catch(() => {})
    await page.waitForTimeout(600)
  }
  if (await page.locator('.el-overlay:visible').count()) {
    await page.keyboard.press('Escape')
    await page.waitForTimeout(500)
  }
}

/** 打开导入弹窗（每次都会重置文件与结果） */
async function openImport(label) {
  lastStep = 'open-import:' + label
  await closeImport()
  await page.getByRole('button', { name: 'Excel 导入' }).first().click()
  await page.waitForTimeout(400)
  const title = (await dialog().locator('.el-dialog__title').innerText()).trim()
  check(`${label}：弹窗标题是「Excel 导入」`, title === 'Excel 导入', title)
}

/** 上传一个文件（el-upload 手动模式，input 是隐藏的，直接塞路径） */
async function pick(label, file) {
  lastStep = 'pick:' + label
  await dialog().locator('input[type="file"]').setInputFiles(file)
  await page.waitForTimeout(300)
  check(`${label}：文件已选中（按钮解除禁用）`,
    await dialog().getByRole('button', { name: '开始导入' }).isEnabled())
}

/** 点一个底部按钮并等接口回来 */
async function clickFooter(label, name) {
  lastStep = `${name}:${label}`
  const btn = dialog().getByRole('button', { name }).first()
  const [resp] = await Promise.all([
    page.waitForResponse(r => r.url().includes('/import') && r.request().method() === 'POST', { timeout: 30000 })
      .catch(() => null),
    btn.click()
  ])
  await page.waitForTimeout(600)
  return resp
}

const alertText = async () => (await dialog().locator('.el-alert__title').allInnerTexts()).join(' | ')
const errorRows = async () => dialog().locator('.el-table__body tr').count()

/**
 * 删掉本轮（以及上次中断残留的）E2E-IMP-* 主数据，保证脚本可以反复跑。
 * 只在浏览器里用登录态调接口，不碰 psql。
 */
async function cleanupImported() {
  return page.evaluate(async () => {
    const token = localStorage.getItem('token')
    const h = { Authorization: `Bearer ${token}` }
    let removed = 0
    for (const kind of ['materials', 'suppliers']) {
      const res = await fetch(`/api/v1/base/${kind}?pageNum=1&pageSize=200&keyword=E2E-IMP`, { headers: h })
      const body = await res.json()
      const rows = body?.data?.records ?? []
      for (const row of rows) {
        const d = await fetch(`/api/v1/base/${kind}/${row.id}`, { method: 'DELETE', headers: h })
        const db = await d.json()
        if (db?.code === 0) removed++
      }
    }
    return removed
  })
}

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // 上一次跑挂了会留下 E2E-IMP-*，先清干净再开始（脚本必须可重复跑）
  lastStep = 'pre-clean'
  const preCleaned = await cleanupImported()
  console.log(`（开跑前清理残留 ${preCleaned} 行）`)

  // ---------------------------------------------------------------- 1. 物料页：按钮 + 模板
  lastStep = 'material-page'
  await page.goto(BASE + '/base/materials', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('物料页：有「Excel 导入」按钮', await page.getByRole('button', { name: 'Excel 导入' }).first().isVisible())

  await openImport('物料')
  await page.screenshot({ path: 'e2e/m93-01-import-dialog.png', fullPage: false })

  lastStep = 'template'
  const [tpl] = await Promise.all([
    page.waitForEvent('download', { timeout: 30000 }),
    dialog().getByRole('button', { name: '下载模板' }).click()
  ])
  const tplName = tpl.suggestedFilename()
  const tplPath = await tpl.path()
  const tplSize = tplPath ? fs.statSync(tplPath).size : 0
  check('模板：文件名是「物料导入模板.xlsx」', tplName === '物料导入模板.xlsx', tplName)
  check('模板：文件非空（>2000 bytes）', tplSize > 2000, tplSize + ' bytes')

  // ---------------------------------------------------------------- 2. 行级错误：3 行有问题 → 整份不写
  await pick('坏文件', BAD_XLSX)
  await clickFooter('坏文件', '仅校验')
  const badText = await alertText()
  check('坏文件：提示「4 行有问题，整份未写入」', /4 行有问题，整份未写入/.test(badText), badText)
  const badRows = await errorRows()
  check('坏文件：错误表格 4 行', badRows === 4, badRows + ' 行')
  const badBody = await dialog().locator('.el-table__body').innerText()
  check('坏文件：报出「文件内编码重复」', /重复/.test(badBody), badBody.replace(/\n/g, ' / ').slice(0, 160))
  check('坏文件：报出缺必填「物料名称」', /物料名称/.test(badBody))
  check('坏文件：报出「采购价」负数', /采购价/.test(badBody))
  await page.screenshot({ path: 'e2e/m93-02-import-errors.png', fullPage: false })

  // ---------------------------------------------------------------- 3. 文件级错误：缺必需列
  await openImport('缺列文件')
  await pick('缺列文件', NOCOL_XLSX)
  await clickFooter('缺列文件', '开始导入')
  const fileLevelMsg = await page.locator('.el-message--error').last().innerText().catch(() => '')
  check('缺列文件：弹出文件级错误（提到缺列）', /列/.test(fileLevelMsg), fileLevelMsg.slice(0, 120))
  check('缺列文件：弹窗里没有结果区（未进逐行校验）', !/行有问题/.test(await alertText()))
  await page.screenshot({ path: 'e2e/m93-03-file-level-error.png', fullPage: false })

  // ---------------------------------------------------------------- 4. 仅校验通过
  await openImport('好文件-校验')
  await pick('好文件', OK_XLSX)
  await clickFooter('好文件', '仅校验')
  const dryText = await alertText()
  check('好文件：仅校验提示「校验通过：5 行都可以导入」', /校验通过：5 行都可以导入/.test(dryText), dryText)
  check('好文件：仅校验后仍可再次操作', await dialog().getByRole('button', { name: '开始导入' }).isEnabled())
  await page.screenshot({ path: 'e2e/m93-04-preview-ok.png', fullPage: false })

  // ---------------------------------------------------------------- 5. 真导入
  lastStep = 'commit'
  await clickFooter('好文件', '开始导入')
  const okText = await alertText()
  check('好文件：提示「导入成功：写入 5 行」', /导入成功：写入 5 行/.test(okText), okText)
  await page.waitForTimeout(1200)
  await closeImport()
  await page.fill('.toolbar input[placeholder*="搜索"]', 'E2E-IMP')
  await page.getByRole('button', { name: '搜索' }).first().click()
  await page.waitForTimeout(1500)
  const listRows = await page.locator('.el-table__body tr').count()
  check('好文件：列表按关键字搜到 5 行', listRows === 5, listRows + ' 行')
  check('好文件：列表出现 E2E-IMP-001',
    (await page.locator('.el-table__body').innerText()).includes('E2E-IMP-001'))
  await page.screenshot({ path: 'e2e/m93-05-imported-list.png', fullPage: false })

  // ---------------------------------------------------------------- 6. 二次导入同一文件 → 全部「已存在」
  await openImport('重复导入')
  await pick('重复导入', OK_XLSX)
  await clickFooter('重复导入', '开始导入')
  const dupText = await alertText()
  check('重复导入：提示 5 行有问题、整份未写入', /5 行有问题，整份未写入/.test(dupText), dupText)
  check('重复导入：错误原因是「已存在」',
    /已存在/.test(await dialog().locator('.el-table__body').innerText()))
  await page.screenshot({ path: 'e2e/m93-06-duplicate.png', fullPage: false })

  // ---------------------------------------------------------------- 7. 供应商页真导入
  lastStep = 'supplier'
  await page.goto(BASE + '/base/suppliers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('供应商页：有「Excel 导入」按钮', await page.getByRole('button', { name: 'Excel 导入' }).first().isVisible())
  await openImport('供应商')
  await pick('供应商', SUP_XLSX)
  await clickFooter('供应商', '开始导入')
  check('供应商：提示「导入成功：写入 2 行」', /导入成功：写入 2 行/.test(await alertText()), await alertText())
  await page.waitForTimeout(1000)
  await page.screenshot({ path: 'e2e/m93-07-supplier.png', fullPage: false })

  // ---------------------------------------------------------------- 8. 客户页：按钮存在（本轮不造客户数据）
  lastStep = 'customer'
  await page.goto(BASE + '/base/customers', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  check('客户页：有「Excel 导入」按钮', await page.getByRole('button', { name: 'Excel 导入' }).first().isVisible())
  await openImport('客户')
  const cols = await dialog().getByText(/最多 5000 行/).count()
  check('客户：弹窗有填写提示', cols >= 1)

  // ---------------------------------------------------------------- 清理本轮导入的数据
  lastStep = 'cleanup'
  await page.waitForTimeout(300)
  const cleaned = await cleanupImported()
  check('收尾：已删除本轮导入的 7 行（5 物料 + 2 供应商）', cleaned === 7, cleaned + ' 行')
} catch (e) {
  fail++
  console.log(`[FAIL] 执行中断 @${lastStep} → ${e?.message}`)
} finally {
  check('全程无前端报错（pageerror / console.error / 导入接口 code≠0）', errors.length === 0,
    errors.slice(0, 5).join(' | '))
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
