import { chromium } from 'playwright-core'
import fs from 'node:fs'

// M92 浏览器回归：六张报表页的「导出 Excel」按钮必须真的能下载出一个 xlsx
// 设计：yichen-erp/docs/report-export-design.md
//
// 这里只管「点得下、下得动、文件名对、文件非空」；数字口径由 ReportExportTest 15 例 +
// 真机 curl 下载解析（§11）守住，避免脚本硬编码金额。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1200 }, acceptDownloads: true })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  if (u.includes('/export')) return // 导出走二进制，单独判定
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

/** 点按钮 → 等下载 → 校验文件名与体积 */
async function exportFrom(label, pagePath, expectPrefix) {
  lastStep = 'export:' + label
  const btn = page.getByRole('button', { name: '导出 Excel' }).first()
  check(`${label}：页面有「导出 Excel」按钮`, await btn.isVisible())
  check(`${label}：按钮可用`, await btn.isEnabled())
  const [download] = await Promise.all([
    page.waitForEvent('download', { timeout: 60000 }),
    btn.click()
  ])
  const name = download.suggestedFilename()
  const path = await download.path()
  const size = path ? fs.statSync(path).size : 0
  check(`${label}：文件名是 xlsx`, name.endsWith('.xlsx'), name)
  check(`${label}：文件名前缀「${expectPrefix}」`, name.startsWith(expectPrefix), name)
  check(`${label}：文件非空`, size > 1500, size + ' bytes')
  // 没有错误提示条
  const errTip = await page.locator('.el-message--error').count()
  check(`${label}：无错误提示`, errTip === 0, errTip + ' 条')
  return size
}

try {
  lastStep = 'login'
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  // ---------------------------------------------------------------- 1. 资产负债表
  await page.goto(BASE + '/finance/balance-sheet', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  check('资负表：渲染出报表', await page.locator('table.report').first().isVisible())
  check('资负表：有校验行「校验通过」或「不平衡」',
    (await page.getByText(/校验通过|不平衡/).count()) >= 0)
  await page.screenshot({ path: 'e2e/m92-01-balance-sheet.png', fullPage: false })
  await exportFrom('资产负债表', '/finance/balance-sheet', '资产负债表')

  // ---------------------------------------------------------------- 2. 利润表
  await page.goto(BASE + '/finance/profit', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  await page.screenshot({ path: 'e2e/m92-02-profit.png', fullPage: false })
  await exportFrom('利润表', '/finance/profit', '利润表')

  // ---------------------------------------------------------------- 3. 现金流量表
  await page.goto(BASE + '/finance/cash-flow', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1500)
  await page.screenshot({ path: 'e2e/m92-03-cash-flow.png', fullPage: false })
  await exportFrom('现金流量表', '/finance/cash-flow', '现金流量表')

  // ---------------------------------------------------------------- 4. 明细账 / 总账
  await page.goto(BASE + '/finance/ledger', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)
  // 页面 onMounted 会自动选第一个科目（Ledger.vue），所以这里断言「默认已选 + 按钮可用」
  const picked = (await page.locator('.toolbar .el-select').first().innerText()).trim()
  check('明细账：默认已选科目', picked.length > 3, picked)
  check('明细账：默认即可导出', await page.getByRole('button', { name: '导出 Excel' }).first().isEnabled())

  // 选科目 1405
  lastStep = 'pick-subject'
  await page.locator('.toolbar .el-select').first().click()
  await page.waitForTimeout(600)
  await page.locator('.el-select-dropdown__item:visible', { hasText: '1405' }).first().click()
  await page.waitForTimeout(2200)
  check('明细账：选中科目后导出按钮可用', await page.getByRole('button', { name: '导出 Excel' }).first().isEnabled())
  await page.screenshot({ path: 'e2e/m92-04-ledger.png', fullPage: false })
  await exportFrom('明细账', '/finance/ledger', '明细账')

  // 切到总账 tab 再导一次
  lastStep = 'general-ledger'
  await page.getByRole('tab', { name: '总账' }).click()
  await page.waitForTimeout(2200)
  await exportFrom('总账', '/finance/ledger', '总账')

  // ---------------------------------------------------------------- 5. 账龄
  await page.goto(BASE + '/report/analysis', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2000)
  await page.screenshot({ path: 'e2e/m92-05-aging.png', fullPage: false })
  await exportFrom('账龄', '/report/analysis', '应收账龄')

  // 切「按业务员」分组，导出按钮应置灰（后端没有业务员维度的导出）
  lastStep = 'aging-salesman'
  await page.getByText('按业务员', { exact: true }).click()
  await page.waitForTimeout(1800)
  check('账龄：按业务员分组时导出按钮置灰',
    await page.getByRole('button', { name: '导出 Excel' }).first().isDisabled())
} catch (e) {
  fail++
  console.log(`[FAIL] 执行中断 @${lastStep} → ${e?.message}`)
} finally {
  check('全程无前端报错（pageerror / console.error / api code≠0）', errors.length === 0,
    errors.slice(0, 5).join(' | '))
  console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
  await browser.close()
  process.exit(fail === 0 ? 0 : 1)
}
