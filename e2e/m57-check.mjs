import { chromium } from 'playwright-core'

// M57 回归：单据级「业务单 ↔ 存货凭证」缺口对账（docs/voucher-gap-reconcile-design.md）
// 关键断言：自检抽屉出现两个页签；切到「按单据」才请求 voucher-gap；三张指标卡在位；
// 缺口合计 = 估值差异（一致）；分档含 缺凭证 / 凭证已作废 / 无业务单号 / 一致；
// 明细能点到具体单号；按族过滤时明说「不比对」；无接口与页面异常。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })

let gapCalls = 0
let gapQuery = ''
page.on('response', async r => {
  const u = r.url()
  if (u.includes('/reports/inventory/voucher-gap')) {
    gapCalls++
    gapQuery = u.split('?')[1] || ''
  }
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 70)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

/** 选下拉：必须挑「可见的那个」popper（AGENTS.md 坑 33） */
async function pickOption(root, optionText) {
  await root.locator('.el-select').first().click()
  await page.waitForTimeout(600)
  const dd = page.locator('.el-select-dropdown:visible')
  const item = optionText
    ? dd.locator('.el-select-dropdown__item', { hasText: optionText }).first()
    : dd.locator('.el-select-dropdown__item').first()
  await item.click()
  await page.waitForTimeout(1500)
}

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)
  check('登录成功', !page.url().includes('/login'), page.url())

  await page.goto(BASE + '/report/inventory-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2500)

  // ---- M56 页签仍在（不回归） ----
  check('工具栏仍有「记账范围自检」按钮',
    (await page.getByRole('button', { name: '记账范围自检' }).count()) > 0)

  // ---- 打开抽屉：两个页签 ----
  await page.getByRole('button', { name: '记账范围自检' }).click()
  await page.waitForTimeout(2000)
  const drawer = page.locator('.el-drawer').last()
  await drawer.waitFor({ state: 'visible', timeout: 8000 })
  const tabs = (await drawer.locator('.el-tabs__item').allInnerTexts()).map(flat)
  check('抽屉有两个页签「按类型 / 按单据」',
    tabs.includes('按类型') && tabs.includes('按单据'), tabs.join(','))
  check('打开时默认只看类型级、未请求缺口接口', gapCalls === 0, `${gapCalls} 次`)
  const dtextType = flat(await drawer.innerText())
  check('类型级内容未回归（中性净额在位）', dtextType.includes('中性净额'), dtextType.slice(0, 120))

  // ---- 切到「按单据」 ----
  await drawer.locator('.el-tabs__item', { hasText: '按单据' }).click()
  await page.waitForTimeout(2500)
  check('切页签后调用了 voucher-gap 接口', gapCalls === 1, `${gapCalls} 次 query=${gapQuery}`)
  check('请求带 asOf 参数', gapQuery.includes('asOf='), gapQuery)

  const gap = flat(await drawer.innerText())
  check('指标卡：「单据级缺口」', gap.includes('单据级缺口'))
  check('指标卡：「与估值页差异是否一致」', gap.includes('与估值页差异是否一致'))
  check('指标卡：「参与对账 / 一致 / 有差异」', gap.includes('参与对账'))
  check('缺口合计显示真实差额 -896.20', gap.includes('¥-896.20'), gap.slice(0, 300))
  check('与估值差异判定为「一致」', gap.includes('一致（估值'), gap.slice(0, 300))
  check('单据统计在位（161 张）', gap.includes('161张单'), gap.slice(0, 300))

  // 分档表：四类都应该出现（真机数据：缺凭证 3 / 已作废 7 / 无单号 2 / 一致 149）
  check('分档含「缺凭证」', gap.includes('缺凭证'))
  check('分档含「凭证已作废」', gap.includes('凭证已作废'))
  check('分档含「无业务单号」', gap.includes('无业务单号'))
  check('差额方向说清「总账少 / 总账多」', gap.includes('总账少¥') && gap.includes('总账多¥'), gap.slice(0, 400))
  // 差额列不能把负号糊在金额上（库存列本身可以带符号，那是流水方向）
  const diffTexts = await drawer.locator('.el-table').nth(1)
    .locator('tbody tr td:nth-child(6)').allInnerTexts()
  check('差额列没有裸露负号', diffTexts.every(t => !flat(t).startsWith('¥-')),
    diffTexts.slice(0, 4).map(flat).join('|'))
  check('差额列只有「总账少 / 总账多 / 一致」三种说法',
    diffTexts.every(t => /^(总账少|总账多|一致)/.test(flat(t))), diffTexts.slice(0, 4).map(flat).join('|'))

  // 明细：点到具体单号
  check('明细能定位到 RK20261205-005', gap.includes('RK20261205-005'))
  check('明细能定位到 SD20261205-001', gap.includes('SD20261205-001'))
  const rows = await drawer.locator('.el-table__body tbody tr').count()
  check('明细表格有数据行', rows > 0, `${rows} 行`)

  // 口径说明：只读、不自动补账
  check('页脚说明含「只读」与「补账」', gap.includes('只读') && gap.includes('补账'), gap.slice(-260))

  await page.screenshot({ path: 'e2e/m57-voucher-gap.png', fullPage: false })

  // ---- 按业务族过滤：明说不比对 ----
  await pickOption(drawer, '采购入库')
  await page.waitForTimeout(2000)
  check('按族过滤又请求了一次接口', gapCalls === 2, `${gapCalls} 次 query=${gapQuery}`)
  check('请求带 family= 参数', gapQuery.includes('family='), gapQuery)
  const gapFam = flat(await drawer.innerText())
  check('按族过滤：明说「不比对」', gapFam.includes('按族过滤时不比对'), gapFam.slice(0, 300))

  await page.screenshot({ path: 'e2e/m57-voucher-gap-family.png', fullPage: false })

  // ---- 无异常 ----
  const apiErr = errors.filter(e => e.startsWith('api '))
  check('无接口错误', apiErr.length === 0, apiErr.slice(0, 3).join(' | '))
  check('无页面异常', errors.filter(e => e.startsWith('pageerror')).length === 0,
    errors.filter(e => e.startsWith('pageerror')).slice(0, 2).join(' | '))
} finally {
  await browser.close()
}

console.log(`\n通过 ${pass}，失败 ${fail}`)
if (errors.length) console.log('捕获到的错误：\n' + errors.slice(0, 10).join('\n'))
process.exit(fail === 0 ? 0 : 1)
