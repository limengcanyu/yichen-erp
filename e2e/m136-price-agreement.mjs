import { chromium } from 'playwright-core'
import { execSync } from 'node:child_process'
import { readFileSync } from 'node:fs'

// M136 浏览器回归：供应商价格协议在采购开单链路上真的带价
// 设计：yichen-erp/docs/supplier-price-agreement-design.md
//
// 覆盖：侧栏入口（坑 49 第三处）→ 建一条协议（2.5 元 / 2027-01-01 起）→
//       重叠区间被拒不点名区间算失败 → 订单页选供应商+物料自动带 2.5 且价源「协议价」→
//       手工改 3.1 后价源「手工」、保存后 psql 复核 price_source=MANUAL / agreement_price=2.5 →
//       停用协议 → 订单页回落物料参考进价 4 且价源「参考进价」→ 清理后协议表归零
//
// 前置：后端 18080（含 M136 / V103）、前端 5173 dev server 在跑、本机 docker 有 yichen-postgres。
//       脚本自己造数、自己清理，可重复跑。跑法：仓库根执行 node e2e/m136-price-agreement.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const AGREE_ROUTE = '/purchase/price-agreements'
const ORDER_ROUTE = '/purchase/orders'
const SHOTS = 'e2e/m136'
const SUP_CODE = 'M136E-S1'
const MAT_CODE = 'M136E-M1'
const SUP_ID = '9900031'
const MAT_ID = '9900041'
const MATERIAL_PRICE = 4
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
    psql(`DELETE FROM purchase_order_item WHERE order_id IN (SELECT id FROM purchase_order WHERE remark LIKE 'M136E-%')`)
    psql(`DELETE FROM purchase_order WHERE remark LIKE 'M136E-%'`)
    psql(`DELETE FROM pur_price_agreement WHERE supplier_id = ${SUP_ID}`)
    psql(`DELETE FROM base_supplier WHERE code = '${SUP_CODE}'`)
    psql(`DELETE FROM base_material WHERE code = '${MAT_CODE}'`)
    console.log('[clean] 造数已删（协议/单据/供应商/物料）')
  } catch (e) {
    console.log('[clean] 造数清理失败：' + String(e.message || e).slice(0, 200))
  }
}

cleanup()
// tenant_id=1：业务表由租户拦截器按登录租户拼条件，写 0 会让「供应商不存在」查不到（M135 真机首次踩到）
psql(`INSERT INTO base_supplier (id, tenant_id, code, name) VALUES (${SUP_ID}, 1, '${SUP_CODE}', 'M136E验收供应商')`)
psql(`INSERT INTO base_material (id, tenant_id, code, name, purchase_price) VALUES (${MAT_ID}, 1, '${MAT_CODE}', 'M136E验收物料', ${MATERIAL_PRICE})`)
console.log(`[seed] 供应商 + 物料（参考进价 ${MATERIAL_PRICE}）已造`)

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
  errors.push(`pageerror@${page.url()}: ${String((e && e.message) || detail).slice(0, 300)}`)
})
page.on('console', (m) => { if (m.type() === 'error') errors.push('console.error: ' + m.text().slice(0, 200)) })
page.on('response', async (res) => {
  const url = res.url()
  if (!url.includes('/api/')) return
  const status = res.status()
  if (status >= 500) { badApi.push(`${status} ${url}`); return }
  try {
    const body = await res.json()
    // 预期内的拒单（区间重叠 30002）不算失败
    if (body && body.code && body.code !== 0 && body.code !== 30002) badApi.push(`${body.code} ${url} ${body.message}`)
  } catch { /* 非 JSON 忽略 */ }
})

// element-plus 的下拉是 body 下的 popper，页面上会同时挂着多个（坑 33）：
// 读本次打开的那个 input 的 aria-controls 精确定位（比全局按 visibility 过滤更稳）
async function pickOptionFrom(select, keyword) {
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
  check('侧栏有「供应商价格协议」入口（坑 49 第三处）',
    sideText.includes('供应商价格协议'), sideText.includes('供应商价格协议') ? '' : sideText.slice(0, 120))
  const alertText = await page.locator('.el-alert').first().innerText().catch(() => '')
  check('区间说明 alert 写明「区间相交会被拒」「停用行仍占位置」',
    alertText.includes('区间相交') && alertText.includes('停用'),
    alertText.slice(0, 80))

  // ---------------------------------------------------------------- 2 建协议
  await page.getByRole('button', { name: '新增协议' }).click()
  const dlg = page.locator('.el-dialog:visible')
  await dlg.waitFor({ state: 'visible' })
  await pickOptionFrom(dlg.locator('.el-select').nth(0), SUP_CODE)
  await pickOptionFrom(dlg.locator('.el-select').nth(1), MAT_CODE)
  const priceInput = dlg.locator('.el-input-number input').nth(0)
  await priceInput.fill('2.5')
  await priceInput.blur()
  const fromInput = dlg.locator('.el-date-editor input').nth(0)
  await fromInput.fill(VALID_FROM)
  await fromInput.press('Enter')
  await dlg.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1400)
  check('协议（2.5 元 / 2027-01-01 起）保存成功', !(await page.locator('.el-dialog:visible').count()))

  const tableText = await page.locator('.el-table').innerText()
  check('列表回填供应商名与物料编码（坑 58 展示字段）',
    tableText.includes('M136E验收供应商') && tableText.includes(MAT_CODE), tableText.slice(0, 120))
  check('列表单价与生效区间正确', tableText.includes('2.50') && tableText.includes(VALID_FROM), tableText.slice(0, 160))
  await page.screenshot({ path: `${SHOTS}/01-list.png`, fullPage: true })

  // ---------------------------------------------------------------- 3 区间重叠被拒
  await page.getByRole('button', { name: '新增协议' }).click()
  const dlg2 = page.locator('.el-dialog:visible')
  await dlg2.waitFor({ state: 'visible' })
  await pickOptionFrom(dlg2.locator('.el-select').nth(0), SUP_CODE)
  await pickOptionFrom(dlg2.locator('.el-select').nth(1), MAT_CODE)
  const price2 = dlg2.locator('.el-input-number input').nth(0)
  await price2.fill('2.8')
  await price2.blur()
  const from2 = dlg2.locator('.el-date-editor input').nth(0)
  await from2.fill('2027-06-01')
  await from2.press('Enter')
  const to2 = dlg2.locator('.el-date-editor input').nth(1)
  await to2.fill('2027-12-31')
  await to2.press('Enter')
  await dlg2.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1600)
  const errMsg = await page.locator('.el-message--error').last().innerText().catch(() => '')
  check('区间重叠被拒，报错点名冲突区间与状态',
    errMsg.includes('重叠') && errMsg.includes(VALID_FROM), errMsg.slice(0, 140))
  check('被拒后弹窗仍开着（用户可改区间重存）', await page.locator('.el-dialog:visible').count() > 0)
  await page.screenshot({ path: `${SHOTS}/02-overlap.png`, fullPage: true })
  await dlg2.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(400)

  // ---------------------------------------------------------------- 4 订单页自动取价
  await goto(ORDER_ROUTE)
  await page.getByRole('button', { name: '新建采购订单' }).click()
  const odlg = page.locator('.el-dialog:visible')
  await odlg.waitFor({ state: 'visible' })
  await pickOptionFrom(odlg.locator('.el-form .el-select').first(), SUP_CODE)
  await page.waitForTimeout(300)

  const line = page.locator('.doc-items tbody tr').first()
  await pickOptionFrom(line.locator('.el-select').first(), MAT_CODE)
  await page.waitForTimeout(1200)

  const priceCell = line.locator('td').nth(3).locator('input')
  const srcTag = line.locator('td').nth(3).locator('.src-tag')
  const autoPrice = (await priceCell.inputValue()).trim()
  const autoSrc = (await srcTag.innerText().catch(() => '')).trim()
  check('选物料后单价自动 2.5 且价源「协议价」',
    Math.abs(Number(autoPrice) - 2.5) < 0.001 && autoSrc.includes('协议价'),
    `price=${autoPrice} src=${autoSrc}`)
  await page.screenshot({ path: `${SHOTS}/03-order-agreement.png`, fullPage: true })

  // ---------------------------------------------------------------- 5 手工改价 → 保存 → 落库
  await priceCell.fill('3.1')
  await priceCell.blur()
  await page.waitForTimeout(600)
  const manualSrc = (await srcTag.innerText().catch(() => '')).trim()
  check('手工改价后价源变「手工」', manualSrc.includes('手工'), manualSrc)

  const remarkBox = page.locator('.el-dialog:visible').locator('textarea').first()
  if (await remarkBox.count()) await remarkBox.fill('M136E-1')
  await page.locator('.el-dialog:visible').getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1800)
  const saved = psql(`SELECT i.price, i.price_source, i.agreement_price FROM purchase_order o JOIN purchase_order_item i ON i.order_id = o.id WHERE o.remark = 'M136E-1' ORDER BY o.id DESC LIMIT 1`)
  const [savedPrice, savedSrc, savedAgree] = saved.split('|')
  check('保存后落库：price_source=MANUAL 且留协议价快照 2.5',
    savedSrc === 'MANUAL' && Math.abs(Number(savedPrice) - 3.1) < 0.001 && Math.abs(Number(savedAgree) - 2.5) < 0.001,
    saved)

  // ---------------------------------------------------------------- 6 停用协议 → 回落参考进价
  await goto(AGREE_ROUTE)
  await page.locator('.el-table__body tbody tr').first().getByRole('button', { name: '停用' }).click()
  await page.waitForTimeout(1200)
  check('停用成功（列表显示「停用」）',
    (await page.locator('.el-table').innerText()).includes('停用'))
  await page.screenshot({ path: `${SHOTS}/04-disabled.png`, fullPage: true })

  await goto(ORDER_ROUTE)
  await page.getByRole('button', { name: '新建采购订单' }).click()
  const odlg2 = page.locator('.el-dialog:visible')
  await odlg2.waitFor({ state: 'visible' })
  await pickOptionFrom(odlg2.locator('.el-form .el-select').first(), SUP_CODE)
  const line2 = page.locator('.doc-items tbody tr').first()
  await pickOptionFrom(line2.locator('.el-select').first(), MAT_CODE)
  await page.waitForTimeout(1200)
  const fallbackPrice = (await line2.locator('td').nth(3).locator('input').inputValue()).trim()
  const fallbackSrc = (await line2.locator('td').nth(3).locator('.src-tag').innerText().catch(() => '')).trim()
  check('停用后回落物料参考进价 4 且价源「参考进价」',
    Math.abs(Number(fallbackPrice) - MATERIAL_PRICE) < 0.001 && fallbackSrc.includes('参考进价'),
    `price=${fallbackPrice} src=${fallbackSrc}`)
  await page.screenshot({ path: `${SHOTS}/05-order-fallback.png`, fullPage: true })
  await odlg2.getByRole('button', { name: '取消' }).click()
  await page.waitForTimeout(400)

  // ---------------------------------------------------------------- 7 清理后归零
  cleanup()
  const left = psql(`SELECT count(*) FROM pur_price_agreement WHERE supplier_id = ${SUP_ID}`)
  check('清理后协议表归零', left === '0', `left=${left}`)

  check('无未预期的接口错误（>=500 或非 0/30002）', badApi.length === 0, badApi.slice(0, 3).join(' | '))
  check('无 pageerror / console.error', errors.length === 0, errors.slice(0, 3).join(' | '))
} finally {
  await browser.close()
  console.log(`\n==== M136 浏览器回归：${pass} 通过 / ${fail} 失败 ====`)
  if (fail > 0) process.exitCode = 1
}
