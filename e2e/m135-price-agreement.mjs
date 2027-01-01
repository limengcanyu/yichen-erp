import { chromium } from 'playwright-core'
import { execSync } from 'node:child_process'
import { readFileSync } from 'node:fs'

// M135 浏览器回归：客户价格协议（数量阶梯 + 生效区间）在开单链路上真的带价
// 设计：yichen-erp/docs/customer-price-agreement-design.md
//
// 覆盖：侧栏入口（坑 49 第三处）→ 页面建两条阶梯（1→10 / 100→9）→ 重叠档位被拒且点名档位 →
//       订单页选客户+物料+数量 50 自动带 10 且来源 tag「协议价」→ 数量 120 切到 9 →
//       手工改 8.5 后 tag 变「手工」、保存后 psql 复核 price_source=MANUAL / agreement_price=10 →
//       停用低档 → 订单页回落参考价 20 且 tag「参考价」→ 清理后协议表归零
//
// 前置：后端 18080（含 M135 / V102）、前端 5173 dev server 在跑、本机 docker 有 yichen-postgres。
//       脚本自己造数、自己清理，可重复跑。跑法：仓库根执行 node e2e/m135-price-agreement.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const AGREE_ROUTE = '/sales/price-agreements'
const ORDER_ROUTE = '/sales/orders'
const SHOTS = 'e2e/m135'
const CUST_CODE = 'M135E-C1'
const MAT_CODE = 'M135E-M1'
const CUST_ID = '9900011'
const MAT_ID = '9900021'
// 唯一约束是 (tenant, customer, material, min_qty, COALESCE(valid_from,'1900-01-01'))
// 所以重复档位用「同 min_qty + 同 valid_from」触发；也顺便验证应用层校验先于唯一索引生效
const VALID_FROM = '2027-01-01'

const psql = (sql) => execSync(
  'docker exec -i yichen-postgres psql -U yichen -d yichen_erp -v ON_ERROR_STOP=1 -q -t -A',
  { stdio: 'pipe', input: sql }
).toString().trim()

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

const cleanup = () => {
  try {
    psql(`DELETE FROM sales_order_item WHERE order_id IN (SELECT id FROM sales_order WHERE remark LIKE 'M135E-%')`)
    psql(`DELETE FROM sales_order WHERE remark LIKE 'M135E-%'`)
    psql(`DELETE FROM sales_quotation_item WHERE quotation_id IN (SELECT id FROM sales_quotation WHERE remark LIKE 'M135E-%')`)
    psql(`DELETE FROM sales_quotation WHERE remark LIKE 'M135E-%'`)
    psql(`DELETE FROM sal_price_agreement WHERE customer_id IN (${CUST_ID})`)
    psql(`DELETE FROM base_customer WHERE code IN ('${CUST_CODE}')`)
    psql(`DELETE FROM base_material WHERE code IN ('${MAT_CODE}')`)
    console.log('[clean] 造数已删（协议/单据/客户/物料）')
  } catch (e) {
    console.log('[clean] 造数清理失败：' + String(e.message || e).slice(0, 200))
  }
}

cleanup()
// tenant_id=1：业务表由租户拦截器按登录租户拼接，写 0 会让「客户存在」查不到（M135 真机首次就踩到）
psql(`INSERT INTO base_customer (id, tenant_id, code, name) VALUES (${CUST_ID}, 1, '${CUST_CODE}', 'M135E验收客户')`)
psql(`INSERT INTO base_material (id, tenant_id, code, name, sale_price) VALUES (${MAT_ID}, 1, '${MAT_CODE}', 'M135E验收物料', 20)`)
console.log('[seed] 客户 + 物料（参考价 20）已造')

const token = (() => {
  try {
    return readFileSync('/tmp/erp.token', 'utf8').trim()
  } catch {
    const out = execSync(
      `curl -s -X POST http://127.0.0.1:18080/api/v1/auth/login -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin123"}'`
    ).toString()
    return JSON.parse(out).data.token
  }
})()

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const ctx = await browser.newContext({ viewport: { width: 1560, height: 980 } })
const page = await ctx.newPage()

const badApi = []
page.on('pageerror', (e) => {
  let detail
  try {
    detail = JSON.stringify(e, Object.getOwnPropertyNames(e || {}))
  } catch {
    detail = String(e)
  }
  errors.push(`pageerror@${page.url()}: ${String(e && e.message || detail).slice(0, 300)}`)
})
page.on('console', (m) => { if (m.type() === 'error') errors.push('console.error: ' + m.text().slice(0, 200)) })
page.on('response', async (res) => {
  const url = res.url()
  if (!url.includes('/api/')) return
  const status = res.status()
  if (status >= 500) { badApi.push(`${status} ${url}`); return }
  try {
    const body = await res.json()
    // 预期内的拒单（重复档位 30002）不算失败
    if (body && body.code && body.code !== 0 && body.code !== 30002) badApi.push(`${body.code} ${url} ${body.message}`)
  } catch { /* 非 JSON 忽略 */ }
})

// element-plus 的下拉是 body 下的 popper，页面上会同时挂着多个（坑 33）：只取可见的那个
async function pickOptionFrom(select, keyword) {
  // 精确到「这个 select 自己的下拉」：读 aria-controls 拿到 popper 的 id。
  // 页面上会同时挂着多个 .el-select-dropdown（之前打开过的、别的字段的），全局取第一项会点到别的字段（坑 33）
  const combo = select.locator('input[role="combobox"]')
  await select.click()
  await page.waitForTimeout(350)
  const ddId = await combo.getAttribute('aria-controls')
  const dd = ddId ? page.locator(`#${ddId}`) : page.locator('.el-select-dropdown:visible').last()
  await dd.waitFor({ state: 'visible', timeout: 5000 })
  const items = dd.locator('.el-select-dropdown__item')
  const cnt = await items.count()
  for (let i = 0; i < cnt; i++) {
    const txt = (await items.nth(i).innerText()).trim()
    if (txt.includes(keyword)) { await items.nth(i).click(); return txt }
  }
  throw new Error(`下拉里没有包含「${keyword}」的项`)
}

// 在某个容器（行 / 表单项）里取第一个下拉并选值
async function pickOption(scope, keyword) {
  return pickOptionFrom(scope.locator('.el-select').first(), keyword)
}

async function goto(path) {
  await page.goto(BASE + path, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1200)
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate((t) => localStorage.setItem('token', t), token)
  await page.evaluate(() => localStorage.setItem('realName', 'admin'))

  // ---------------------------------------------------------------- 1 侧栏入口 + 页面可达
  await goto(AGREE_ROUTE)
  const sideText = await page.locator('.side-menu').innerText().catch(() => '')
  check('侧栏有「客户价格协议」入口（坑 49 第三处）', sideText.includes('客户价格协议'), sideText.includes('客户价格协议') ? '' : sideText.slice(0, 120))
  const alertText = await page.locator('.el-alert').first().innerText().catch(() => '')
  check('阶梯说明 alert 写明只存下界 / 停用占档位', alertText.includes('只存下界') && alertText.includes('停用'), alertText.slice(0, 80))

  // ---------------------------------------------------------------- 2 建两条阶梯
  async function createTier(minQty, price) {
    await page.getByRole('button', { name: '新增协议' }).click()
    const dlg = page.locator('.el-dialog:visible')
    await dlg.waitFor({ state: 'visible' })
    await pickOptionFrom(dlg.locator('.el-select').nth(0), CUST_CODE)
    await pickOptionFrom(dlg.locator('.el-select').nth(1), MAT_CODE)
    // 档位 / 单价 两个 el-input-number
    const minInput = dlg.locator('.el-input-number input').nth(0)
    await minInput.fill(String(minQty))
    await minInput.blur()
    const priceInput = dlg.locator('.el-input-number input').nth(1)
    await priceInput.fill(String(price))
    await priceInput.blur()
    // 生效区间起点：date-picker 的第一个 input
    const fromInput = dlg.locator('.el-date-editor input').nth(0)
    await fromInput.fill(VALID_FROM)
    await fromInput.press('Enter')
    await dlg.getByRole('button', { name: '保存' }).click()
    await page.waitForTimeout(1200)
  }

  await createTier(1, 10)
  check('第 1 条阶梯（≥1 → 10）保存成功', !(await page.locator('.el-dialog:visible').count()))

  await createTier(100, 9)
  check('第 2 条阶梯（≥100 → 9）保存成功', !(await page.locator('.el-dialog:visible').count()))

  const rows = await page.locator('.el-table__body tbody tr').count()
  const tableText = await page.locator('.el-table').innerText()
  check('列表两条协议，档位与单价正确',
    tableText.includes('≥ 1') && tableText.includes('≥ 100') && tableText.includes('10.00') && tableText.includes('9.00'),
    `rows=${rows}`)
  check('列表回填客户名与物料编码（坑 58 展示字段）',
    tableText.includes('M135E验收客户') && tableText.includes(MAT_CODE))
  await page.screenshot({ path: `${SHOTS}/01-list.png`, fullPage: true })

  // ---------------------------------------------------------------- 3 重复档位被拒且点名
  await page.getByRole('button', { name: '新增协议' }).click()
  const dlg2 = page.locator('.el-dialog:visible')
  await dlg2.waitFor({ state: 'visible' })
  await pickOptionFrom(dlg2.locator('.el-select').nth(0), CUST_CODE)
  await pickOptionFrom(dlg2.locator('.el-select').nth(1), MAT_CODE)
  const min2 = dlg2.locator('.el-input-number input').nth(0)
  await min2.fill('1')
  await min2.blur()
  const price2 = dlg2.locator('.el-input-number input').nth(1)
  await price2.fill('10.5')
  await price2.blur()
  await dlg2.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1600)
  const errMsg = await page.locator('.el-message--error').last().innerText().catch(() => '')
  check('重复档位被拒，报错点名「档位 1」与「重叠」',
    errMsg.includes('档位 1') && errMsg.includes('重叠'), errMsg.slice(0, 120))
  check('被拒后弹窗仍开着（用户可改档位重存）', await page.locator('.el-dialog:visible').count() > 0)
  await page.screenshot({ path: `${SHOTS}/02-dup-tier.png`, fullPage: true })
  await dlg2.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(400)

  // ---------------------------------------------------------------- 4 订单页取价
  await goto(ORDER_ROUTE)
  await page.getByRole('button', { name: '新建销售订单' }).click()
  const odlg = page.locator('.el-dialog:visible')
  await odlg.waitFor({ state: 'visible' })
  await pickOptionFrom(odlg.locator('.el-form .el-select').first(), CUST_CODE)
  await page.waitForTimeout(300)

  const line = page.locator('.doc-items tbody tr').first()
  await pickOption(line, MAT_CODE)
  await page.waitForTimeout(900)
  const qtyInput = line.locator('td').nth(2).locator('input')
  await qtyInput.fill('50')
  await qtyInput.blur()
  await page.waitForTimeout(900)

  const priceCell = line.locator('td').nth(3).locator('input')
  const srcCell = line.locator('td').nth(6)
  const firstPrice = (await priceCell.inputValue()).trim()
  const firstSrc = (await srcCell.innerText()).trim()
  check('数量 50 → 单价自动 10.0000 且来源「协议价」',
    Math.abs(Number(firstPrice) - 10) < 0.001 && firstSrc.includes('协议价'),
    `price=${firstPrice} src=${firstSrc}`)
  await page.screenshot({ path: `${SHOTS}/03-order-agreement.png`, fullPage: true })

  // ---------------------------------------------------------------- 5 数量切档位
  await qtyInput.fill('120')
  await qtyInput.blur()
  await page.waitForTimeout(900)
  const tier2Price = (await priceCell.inputValue()).trim()
  check('数量 120 → 切到高档 9.0000', Math.abs(Number(tier2Price) - 9) < 0.001, `price=${tier2Price}`)

  // ---------------------------------------------------------------- 6 手工改价 → 保存 → 落库来源
  await qtyInput.fill('50')
  await qtyInput.blur()
  await page.waitForTimeout(700)
  await priceCell.fill('8.5')
  await priceCell.blur()
  await page.waitForTimeout(500)
  // 备注用于清理时定位这单（脚本按 remark LIKE 'M135E-%' 删）
  const remarkBox = page.locator('.el-dialog:visible').locator('textarea').first()
  if (await remarkBox.count()) await remarkBox.fill('M135E-1')
  const manualSrc = (await srcCell.innerText()).trim()
  check('手工改价后来源 tag 变「手工」', manualSrc.includes('手工'), manualSrc)
  await page.screenshot({ path: `${SHOTS}/04-manual-price.png`, fullPage: true })

  await page.locator('.el-dialog:visible').getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1800)
  const saved = psql(`SELECT i.price, i.price_source, i.agreement_price FROM sales_order o JOIN sales_order_item i ON i.order_id = o.id WHERE o.remark = 'M135E-1' ORDER BY o.id DESC LIMIT 1`)
  const [savedPrice, savedSrc, savedAgree] = saved.split('|')
  check('保存后落库：price_source=MANUAL 且留协议价快照 10',
    savedSrc === 'MANUAL' && Math.abs(Number(savedPrice) - 8.5) < 0.001 && Math.abs(Number(savedAgree) - 10) < 0.001,
    saved)

  // ---------------------------------------------------------------- 7 停用低档 → 回落参考价
  await goto(AGREE_ROUTE)
  // 档位列文本必须完全等于「≥ 1」：hasText 是子串匹配，'≥ 1' 会同时命中 '≥ 100'
  const allRows = page.locator('.el-table__body tbody tr')
  const rowCount = await allRows.count()
  let lowRow = null
  for (let i = 0; i < rowCount; i++) {
    const t = (await allRows.nth(i).locator('td').nth(2).innerText()).trim()
    if (t === '≥ 1') { lowRow = allRows.nth(i); break }
  }
  check('定位到档位 ≥1 那一行（不会误停用 ≥100）', !!lowRow)
  if (!lowRow) throw new Error('列表里找不到档位 ≥ 1 的行')
  await lowRow.getByRole('button', { name: '停用' }).click()
  await page.waitForTimeout(1300)
  const statusCell = (await lowRow.locator('td').nth(5).innerText()).trim()
  check('停用后该行状态列显示「停用」', statusCell === '停用', statusCell)
  await page.screenshot({ path: `${SHOTS}/05-disabled.png`, fullPage: true })

  await goto(ORDER_ROUTE)
  await page.getByRole('button', { name: '新建销售订单' }).click()
  const odlg2 = page.locator('.el-dialog:visible')
  await odlg2.waitFor({ state: 'visible' })
  await pickOptionFrom(odlg2.locator('.el-form .el-select').first(), CUST_CODE)
  await page.waitForTimeout(300)
  const line2 = page.locator('.doc-items tbody tr').first()
  await pickOption(line2, MAT_CODE)
  await page.waitForTimeout(900)
  const qty2 = line2.locator('td').nth(2).locator('input')
  await qty2.fill('50')
  await qty2.blur()
  await page.waitForTimeout(900)
  const fallbackPrice = (await line2.locator('td').nth(3).locator('input').inputValue()).trim()
  const fallbackSrc = (await line2.locator('td').nth(6).innerText()).trim()
  check('停用低档后回落物料参考价 20 且来源「参考价」',
    Math.abs(Number(fallbackPrice) - 20) < 0.001 && fallbackSrc.includes('参考价'),
    `price=${fallbackPrice} src=${fallbackSrc}`)
  await page.screenshot({ path: `${SHOTS}/06-fallback.png`, fullPage: true })
} catch (e) {
  check('脚本执行未抛异常', false, String(e.message || e).slice(0, 300))
} finally {
  await browser.close()
}

// ---------------------------------------------------------------- 8 全局断言 + 清理
check('无 pageerror / console.error', errors.length === 0, errors.slice(0, 3).join(' | '))
check('无非预期的接口错误码', badApi.length === 0, badApi.slice(0, 3).join(' | '))

const before = Number(psql(`SELECT count(*) FROM sal_price_agreement`))
cleanup()
const after = Number(psql(`SELECT count(*) FROM sal_price_agreement`))
const leftCust = Number(psql(`SELECT count(*) FROM base_customer WHERE code = '${CUST_CODE}'`))
check('清理后协议表归零、客户物料已删', after === 0 && leftCust === 0, `agreement ${before}→${after}`)

console.log(`\n结果：${pass} 通过 / ${fail} 失败`)
process.exit(fail === 0 ? 0 : 1)
