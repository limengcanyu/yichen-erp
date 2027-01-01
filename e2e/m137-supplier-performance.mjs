import { chromium } from 'playwright-core'
import { execSync } from 'node:child_process'
import { readFileSync } from 'node:fs'

// M137 浏览器回归：供应商绩效评分卡（交付准时率 + 价格偏差 + 退货率）
// 设计：yichen-erp/docs/supplier-performance-design.md
//
// 覆盖：侧栏入口（坑 49 第三处）→ 默认近 90 天加载 → 汇总卡整体准时率 →
//       造数供应商行的三维得分与综合分 → 「归一」标签不出现（三档数据都在）→
//       供应商筛选只剩一行 → 下钻抽屉里的逾期明细（LATE / PARTIAL_LATE）与偏差明细（物料/单价/基准/来源）→
//       快捷「本月」请求确实带上 from/to（坑 68）→ 自己清理造数
//
// 前置：后端 18080（含 M137）、前端 5173 dev server 在跑、本机 docker 有 yichen-postgres。
//       脚本自己造数、自己清理，可重复跑。跑法：仓库根执行 node e2e/m137-supplier-performance.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/report/supplier-performance'
const SHOTS = 'e2e/m137'
const SUP_CODE = 'M137E-US1'
const MAT_CODE = 'MAT-001'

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

// 造数全部落在 99 段 id，清理按 id 前缀 + 供应商编码，不碰真机既有数据
const SUP_ID = '9920001'
const cleanup = () => {
  try {
    psql(`DELETE FROM purchase_receive_item WHERE receive_id BETWEEN 9923000 AND 9923999`)
    psql(`DELETE FROM purchase_receive WHERE id BETWEEN 9923000 AND 9923999`)
    psql(`DELETE FROM purchase_return WHERE id BETWEEN 9924000 AND 9924999`)
    psql(`DELETE FROM purchase_order_item WHERE order_id BETWEEN 9921000 AND 9921999`)
    psql(`DELETE FROM purchase_order WHERE id BETWEEN 9921000 AND 9921999`)
    psql(`DELETE FROM pur_price_agreement WHERE supplier_id = ${SUP_ID}`)
    psql(`DELETE FROM base_supplier WHERE code = '${SUP_CODE}'`)
    console.log('[clean] 造数已删（订单/入库/退货/协议/供应商）')
  } catch (e) {
    console.log('[clean] 造数清理失败：' + String(e.message || e).slice(0, 200))
  }
}

const matId = (() => {
  const id = psql(`SELECT id FROM base_material WHERE code = '${MAT_CODE}' LIMIT 1`)
  if (!id) throw new Error(`真机没有物料 ${MAT_CODE}，先确认库里基础资料`)
  return id
})()

const seed = () => {
  // tenant_id=1：业务表由租户拦截器按登录租户拼条件（写 0 会查不到）
  psql(`INSERT INTO base_supplier (id, tenant_id, code, name, status, deleted, created_time)
        VALUES (${SUP_ID}, 1, '${SUP_CODE}', 'M137E验收供应商', 'ENABLED', FALSE, NOW())`)
  psql(`INSERT INTO purchase_order (id, tenant_id, doc_no, supplier_id, order_date, total_amount, status, deleted, created_time) VALUES
        (9921001, 1, 'PO-M137E-1', ${SUP_ID}, CURRENT_DATE - 20, 110, 'APPROVED', FALSE, NOW()),
        (9921002, 1, 'PO-M137E-2', ${SUP_ID}, CURRENT_DATE - 20, 100, 'APPROVED', FALSE, NOW()),
        (9921003, 1, 'PO-M137E-3', ${SUP_ID}, CURRENT_DATE - 20, 100, 'APPROVED', FALSE, NOW()),
        (9921004, 1, 'PO-M137E-4', ${SUP_ID}, CURRENT_DATE - 20, 100, 'APPROVED', FALSE, NOW()),
        (9921005, 1, 'PO-M137E-5', ${SUP_ID}, CURRENT_DATE - 20, 20,  'APPROVED', FALSE, NOW()),
        (9921006, 1, 'PO-M137E-6', ${SUP_ID}, CURRENT_DATE - 20, 100, 'APPROVED', FALSE, NOW())`)
  psql(`INSERT INTO purchase_order_item (id, tenant_id, order_id, material_id, quantity, price, amount, received_qty, delivery_date, row_status, deleted, created_time) VALUES
        (9921101, 1, 9921001, ${matId}, 10, 11, 110, 10, CURRENT_DATE - 3,  'NORMAL', FALSE, NOW()),
        (9921102, 1, 9921002, ${matId}, 10, 10, 100, 10, CURRENT_DATE - 10, 'NORMAL', FALSE, NOW()),
        (9921103, 1, 9921003, ${matId}, 10, 10, 100, 10, CURRENT_DATE - 10, 'NORMAL', FALSE, NOW()),
        (9921104, 1, 9921004, ${matId}, 10, 10, 100,  6, CURRENT_DATE - 5,  'NORMAL', FALSE, NOW()),
        (9921105, 1, 9921005, ${matId},  2, 10,  20,  2, NULL,               'NORMAL', FALSE, NOW()),
        (9921106, 1, 9921006, ${matId}, 10, 10, 100,  0, CURRENT_DATE - 3,  'NORMAL', FALSE, NOW())`)
  psql(`INSERT INTO purchase_receive (id, tenant_id, doc_no, order_id, supplier_id, warehouse_id, receive_date, total_qty, status, deleted, created_time) VALUES
        (9923001, 1, 'PR-M137E-1', 9921001, ${SUP_ID}, 1, CURRENT_DATE - 5,  10, 'APPROVED', FALSE, NOW()),
        (9923002, 1, 'PR-M137E-2', 9921002, ${SUP_ID}, 1, CURRENT_DATE - 5,  10, 'APPROVED', FALSE, NOW()),
        (9923003, 1, 'PR-M137E-3', 9921003, ${SUP_ID}, 1, CURRENT_DATE - 12,  4, 'APPROVED', FALSE, NOW()),
        (9923004, 1, 'PR-M137E-4', 9921003, ${SUP_ID}, 1, CURRENT_DATE - 2,   6, 'APPROVED', FALSE, NOW()),
        (9923005, 1, 'PR-M137E-5', 9921004, ${SUP_ID}, 1, CURRENT_DATE - 8,   6, 'APPROVED', FALSE, NOW()),
        (9923006, 1, 'PR-M137E-6', 9921005, ${SUP_ID}, 1, CURRENT_DATE - 4,   2, 'APPROVED', FALSE, NOW())`)
  psql(`INSERT INTO purchase_receive_item (id, tenant_id, receive_id, order_item_id, material_id, quantity, price, amount, row_status, status, deleted, created_time) VALUES
        (9923101, 1, 9923001, 9921101, ${matId}, 10, 11, 110, 'NORMAL', 'ENABLED', FALSE, NOW()),
        (9923102, 1, 9923002, 9921102, ${matId}, 10, 10, 100, 'NORMAL', 'ENABLED', FALSE, NOW()),
        (9923103, 1, 9923003, 9921103, ${matId},  4, 10,  40, 'NORMAL', 'ENABLED', FALSE, NOW()),
        (9923104, 1, 9923004, 9921103, ${matId},  6, 10,  60, 'NORMAL', 'ENABLED', FALSE, NOW()),
        (9923105, 1, 9923005, 9921104, ${matId},  6, 10,  60, 'NORMAL', 'ENABLED', FALSE, NOW()),
        (9923106, 1, 9923006, 9921105, ${matId},  2, 10,  20, 'NORMAL', 'ENABLED', FALSE, NOW())`)
  psql(`INSERT INTO pur_price_agreement (id, tenant_id, status, supplier_id, material_id, price, deleted, created_time)
        VALUES (9925001, 1, 'ENABLED', ${SUP_ID}, ${matId}, 10, FALSE, NOW())`)
  psql(`INSERT INTO purchase_return (id, tenant_id, doc_no, supplier_id, warehouse_id, return_date, total_qty, total_amount, status, deleted, created_time)
        VALUES (9924001, 1, 'PX-M137E-1', ${SUP_ID}, 1, CURRENT_DATE - 2, 1, 15, 'APPROVED', FALSE, NOW())`)
  console.log('[seed] 6 单 / 6 入库 / 1 协议(10) / 1 退货(15) 已造')
}

cleanup()
seed()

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
const perfQueries = []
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
page.on('request', (req) => {
  if (req.url().includes('/api/v1/reports/supplier-performance')) perfQueries.push(req.url())
})
page.on('response', async (res) => {
  const url = res.url()
  if (!url.includes('/api/')) return
  if (res.status() >= 500) { badApi.push(`${res.status()} ${url}`); return }
  try {
    const body = await res.json()
    if (body && body.code && body.code !== 0) badApi.push(`${body.code} ${url} ${body.message}`)
  } catch { /* 非 JSON 忽略 */ }
})

// element-plus 下拉是 body 下的 popper，同时挂着多个（坑 33/63）：按本次 input 的 aria-controls 精确定位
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
  await page.waitForTimeout(1400)
}

async function rowTexts() {
  const rows = page.locator('.el-table__body-wrapper .el-table__body tr')
  const cnt = await rows.count()
  const out = []
  for (let i = 0; i < cnt; i++) {
    out.push((await rows.nth(i).innerText()).replace(/\s+/g, ' '))
  }
  return out
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate((t) => localStorage.setItem('token', t), token)
  await page.evaluate(() => localStorage.setItem('realName', 'admin'))

  // ---------------------------------------------------------------- 1 侧栏入口 + 默认加载
  await goto(ROUTE)
  const sideText = await page.locator('.side-menu').innerText().catch(() => '')
  check('侧栏有「供应商绩效」入口（坑 49 第三处）',
    sideText.includes('供应商绩效'), sideText.includes('供应商绩效') ? '' : sideText.slice(0, 120))

  await page.waitForTimeout(800)
  const firstQuery = perfQueries[0] || ''
  check('首次加载请求带 from/to（坑 68：快捷区间不能被 picker 挂载清空）',
    /from=\d{4}-\d{2}-\d{2}/.test(firstQuery) && /to=\d{4}-\d{2}-\d{2}/.test(firstQuery),
    firstQuery.replace(BASE, '').slice(0, 160))
  const foot = await page.locator('.footnote').first().innerText().catch(() => '')
  check('口径说明写明「一行只判一次」与「缺失维度按剩余权重归一」',
    foot.includes('一行只判一次') && foot.includes('归一'), foot.slice(0, 100))

  // ---------------------------------------------------------------- 2 汇总卡（未筛选时是全局口径）
  const allText = (await page.locator('.metrics').innerText().catch(() => '')).replace(/\s+/g, ' ')
  check('未筛选时汇总卡按全局口径（供应商数 ≥ 1，不是只算本脚本那家）',
    /(\d+) 个供应商/.test(allText) && Number((allText.match(/(\d+) 个供应商/) || [])[1] || 0) >= 1,
    allText.slice(0, 140))

  // ---------------------------------------------------------------- 3 造数供应商行
  const supSelect = page.locator('.toolbar .el-select').first()
  await pickOptionFrom(supSelect, SUP_CODE)
  await page.getByRole('button', { name: '查询' }).click()
  await page.waitForTimeout(1200)
  const rows = await rowTexts()
  const mine = rows.find((t) => t.includes(SUP_CODE))
  check('筛选后表格只剩本脚本的供应商一行', rows.length === 1 && !!mine,
    `rows=${rows.length} first=${(rows[0] || '').slice(0, 60)}`)
  check('准时率 50.0%（2 / 4 行）', !!mine && mine.includes('50.0%') && mine.includes('2 / 4'), mine || '')
  check('交付行数合并列显示「逾期 2 · 无交期 1」', !!mine && mine.includes('逾期 2') && mine.includes('无交期 1'), mine || '')
  check('价格偏差 +2.63%、可比 6 行、无基准 0', !!mine && mine.includes('+2.63%') && mine.includes('6 行可比'), mine || '')
  check('退货率 3.85% 且退货金额 15.00', !!mine && mine.includes('3.85%') && mine.includes('15.00'), mine || '')
  check('三维得分 50.0 / 94.7 / 80.8',
    !!mine && mine.includes('交付 50.0') && mine.includes('价格 94.7') && mine.includes('退货 80.8'), mine || '')
  check('综合分 72.6 且等级 C（三档齐全时不出现「归一」标签）',
    !!mine && mine.includes('72.6') && /\bC\b/.test(mine) && !mine.includes('归一'), mine || '')

  const metricText = (await page.locator('.metrics').innerText().catch(() => '')).replace(/\s+/g, ' ')
  check('筛选后汇总卡整体准时率 50.0%（4 行分母、2 行准时）',
    metricText.includes('50.0%'), metricText.slice(0, 160))
  check('筛选后「无承诺交期行」= 1、「至今一笔未收」= 1、「样本不足供应商」= 0（6 行 ≥ 5）',
    /无承诺交期行 1 /.test(metricText + ' ') && metricText.includes('1 未交') &&
    /样本不足供应商 0 /.test(metricText + ' '), metricText.slice(0, 200))

  // ---------------------------------------------------------------- 4 下钻抽屉
  await page.getByRole('button', { name: '下钻' }).first().click()
  const dlg = page.locator('.el-dialog:visible')
  await dlg.waitFor({ state: 'visible', timeout: 5000 })
  await page.waitForTimeout(400)
  const dlgText = (await dlg.innerText()).replace(/\s+/g, ' ')
  check('抽屉逾期明细两条：PO-M137E-2「首批晚到」+ PO-M137E-4「收不齐」',
    dlgText.includes('PO-M137E-2') && dlgText.includes('首批晚到') &&
    dlgText.includes('PO-M137E-4') && dlgText.includes('收不齐'), dlgText.slice(0, 200))
  check('抽屉偏差明细带物料编码（不是只给 id，坑 58 同类）',
    dlgText.includes(MAT_CODE), dlgText.slice(0, 200))
  check('抽屉偏差明细：单价 11.00、基准 10.00、偏差 +10.00%、来源「协议表」',
    dlgText.includes('11.00') && dlgText.includes('10.00') && dlgText.includes('+10.00%') &&
    dlgText.includes('协议表'), dlgText.slice(0, 260))
  await dlg.locator('.el-dialog__headerbtn').click().catch(() => {})
  await page.waitForTimeout(400)

  // ---------------------------------------------------------------- 5 快捷区间（坑 68 第二面）
  perfQueries.length = 0
  await page.getByRole('button', { name: '本月' }).click()
  await page.waitForTimeout(1200)
  const monthQuery = perfQueries[0] || ''
  const monthFrom = (monthQuery.match(/from=(\d{4}-\d{2}-\d{2})/) || [])[1] || ''
  const monthTo = (monthQuery.match(/to=(\d{4}-\d{2}-\d{2})/) || [])[1] || ''
  const todayStr = new Date().toISOString().slice(0, 10)
  check('「本月」右端点 cap 到今天（不做未来区间）', monthTo === todayStr, `to=${monthTo} today=${todayStr}`)
  check('「本月」起始 = 当月 1 日', monthFrom.endsWith('-01'), `from=${monthFrom}`)

  // ---------------------------------------------------------------- 6 无 pageerror / 无 5xx
  check('无 pageerror / console.error（await 全带 catch，坑 242）', errors.length === 0, errors.slice(0, 3).join(' | '))
  check('无 5xx、无 code≠0 响应', badApi.length === 0, badApi.slice(0, 3).join(' | '))

  await page.screenshot({ path: `${SHOTS}/supplier-performance.png`, fullPage: true }).catch(() => {})
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + String(e && e.message || e).slice(0, 400))
} finally {
  await ctx.close()
  await browser.close()
  cleanup()
  console.log(`\n== M137 e2e: ${pass} 通过 / ${fail} 失败 ==`)
  process.exit(fail === 0 ? 0 : 1)
}
