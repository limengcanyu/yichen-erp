import { chromium } from 'playwright-core'
import { execSync } from 'node:child_process'
import { readFileSync } from 'node:fs'

// M139 浏览器回归：客户准入门禁（停用生效 + 暂停发货）
// 设计：yichen-erp/docs/customer-admission-design.md
//
// 覆盖：客户列表状态列标签（必须是「暂停发货」不是「暂停采购」，共用 BaseList 不能串台）→
//       暂停发货必填原因（空原因被拦）→ 暂停后行上红标签 + tooltip 带原因与日期 →
//       操作列宽度够（编辑 / 暂停发货 / 删除 不折行，坑 59）→ 停用 / 启用互斥 →
//       销售订单页选中不可发货客户时下拉标注 + 提示行（D5）→
//       编辑弹窗整行回填后提交不会改动准入字段（坑 251 的后门防护）→ 恢复发货清空标签与四列 →
//       无 pageerror / 无 5xx / 无 code≠0
//
// 前置：后端 18080（含 M139）、前端 5173 dev server 在跑、本机 docker 有 yichen-postgres。
//       脚本自己造数、自己清理，可重复跑。跑法：仓库根执行 node e2e/m139-customer-admission.mjs

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const ROUTE = '/base/customers'
const SHOTS = 'e2e/m139'
const CUS_CODE = 'M139E-C1'

const psql = (sql) => execSync(
  'docker exec -i yichen-postgres psql -U yichen -d yichen_erp -v ON_ERROR_STOP=1 -q -t -A',
  { stdio: 'pipe', input: sql }
).toString().trim()

const errors = []
const badApi = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}

// 造数落在 99 段 id，清理按 id 与编码，不碰真机既有数据
const CUS_ID = '9940001'
const cleanup = () => {
  try {
    psql(`DELETE FROM sales_order_item WHERE order_id BETWEEN 9941000 AND 9941999`)
    psql(`DELETE FROM sales_order WHERE id BETWEEN 9941000 AND 9941999`)
    psql(`DELETE FROM base_customer WHERE id = ${CUS_ID} OR code = '${CUS_CODE}'`)
    console.log('[clean] 造数已删（客户 / 订单）')
  } catch (e) {
    console.log('[clean] 造数清理失败：' + String(e.message || e).slice(0, 200))
  }
}

const seed = () => {
  cleanup()
  // tenant_id=1：业务表由租户拦截器按登录租户拼条件（写 0 会查不到）
  psql(`INSERT INTO base_customer (id, tenant_id, code, name, status, blocked, credit_days, deleted, created_time)
        VALUES (${CUS_ID}, 1, '${CUS_CODE}', 'M139E准入验收客户', 'ENABLED', FALSE, 30, FALSE, NOW())`)
}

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

seed()

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const ctx = await browser.newContext({ viewport: { width: 1560, height: 980 } })
const page = await ctx.newPage()

page.on('pageerror', (e) => {
  errors.push(`pageerror@${page.url()}: ${String((e && e.message) || e).slice(0, 300)}`)
})
page.on('console', (m) => { if (m.type() === 'error') errors.push('console.error: ' + m.text().slice(0, 200)) })
page.on('response', async (res) => {
  const url = res.url()
  if (!url.includes('/api/')) return
  if (res.status() >= 500) { badApi.push(`${res.status()} ${url}`); return }
  try {
    const body = await res.json()
    if (body && body.code && body.code !== 0) badApi.push(`${body.code} ${url} ${body.message}`)
  } catch { /* 非 JSON 忽略 */ }
})

async function goto(path) {
  await page.goto(BASE + path, { waitUntil: 'domcontentloaded' })
  await page.waitForTimeout(1400)
}

/** 行内状态标签文本（不含按钮文案——「暂停发货」既是标签也是按钮，坑 252） */
async function tagTexts(row) {
  const tags = row.locator('.el-tag')
  const out = []
  const cnt = await tags.count()
  for (let i = 0; i < cnt; i++) out.push((await tags.nth(i).innerText()).trim())
  return out
}

function rowOf(keyword) {
  return page.locator('.el-table__body-wrapper .el-table__body tr', { hasText: keyword }).first()
}

async function boxInput(value) {
  const box = page.locator('.el-message-box:visible')
  await box.waitFor({ state: 'visible', timeout: 5000 })
  const input = box.locator('input')
  if (await input.count()) {
    await input.fill(value)
  }
  return box
}
async function boxConfirm() {
  const box = page.locator('.el-message-box:visible')
  await box.locator('.el-message-box__btns .el-button--primary').click()
  await page.waitForTimeout(900)
}
async function boxError() {
  const el = page.locator('.el-message-box:visible .el-message-box__errormsg')
  return (await el.count()) ? (await el.first().innerText()).trim() : ''
}

async function refreshList() {
  const search = page.getByRole('button', { name: '查询' })
  if (await search.count()) {
    await search.first().click()
    await page.waitForTimeout(900)
  }
}

try {
  await page.goto(BASE + '/login', { waitUntil: 'domcontentloaded' })
  await page.evaluate((t) => localStorage.setItem('token', t), token)
  await page.evaluate(() => localStorage.setItem('realName', 'admin'))

  // ---------------------------------------------------------------- 1 列表初始态 + 文案不串台
  await goto(ROUTE + '?keyword=' + CUS_CODE)
  await page.waitForTimeout(900)
  const row = rowOf(CUS_CODE)
  await row.waitFor({ state: 'visible', timeout: 8000 })
  let rowText = (await row.innerText()).replace(/\s+/g, ' ')
  let tags = await tagTexts(row)
  check('造数客户出现在列表且状态为「启用」、无冻结标签',
    rowText.includes(CUS_CODE) && tags.includes('启用') && tags.length === 1, `tags=${tags.join('/')}`)
  check('操作列出现「暂停发货」（共用 BaseList 的文案不能还是「暂停采购」）',
    rowText.includes('暂停发货') && !rowText.includes('暂停采购'), rowText.slice(0, 160))

  // ---------------------------------------------------------------- 2 操作列宽度（坑 59）
  const cellBox = await row.locator('td:last-child .cell').boundingBox()
  const delBox = await row.getByRole('button', { name: '删除' }).boundingBox()
  check('操作列里「删除」按钮与单元格同高（编辑/暂停发货/删除 没折行）',
    !!cellBox && !!delBox && delBox.height <= cellBox.height + 2,
    `cell=${cellBox && Math.round(cellBox.height)} del=${delBox && Math.round(delBox.height)}`)

  // ---------------------------------------------------------------- 3 暂停发货：原因必填
  await row.getByRole('button', { name: '暂停发货' }).click()
  const promptOk = await page.locator('.el-message-box:visible').waitFor({ state: 'visible', timeout: 5000 })
    .then(() => true).catch(() => false)
  check('点「暂停发货」弹出输入原因的对话框', promptOk)
  await boxInput('   ')
  await boxConfirm()
  const err = await boxError()
  check('空原因被前端拦住（提示请填写原因 / 不超过 200 字）', err.includes('原因'), err)
  await boxInput('欠款催收中，暂停发货')
  await boxConfirm()
  await page.waitForTimeout(700)
  tags = await tagTexts(rowOf(CUS_CODE))
  check('暂停后行上出现红色「暂停发货」标签，状态仍是「启用」（两档正交）',
    tags.includes('暂停发货') && tags.includes('启用'), `tags=${tags.join('/')}`)

  // tooltip 带原因与日期
  await rowOf(CUS_CODE).locator('text=暂停发货').first().hover()
  await page.waitForTimeout(600)
  const tip = await page.locator('.el-popper:visible').first().innerText().catch(() => '')
  check('「暂停发货」标签的 tooltip 带原因与日期',
    tip.includes('欠款催收中') && /\d{4}-\d{2}-\d{2}/.test(tip), tip.replace(/\s+/g, ' ').slice(0, 120))

  const dbBlocked = psql(`SELECT blocked || '|' || block_reason FROM base_customer WHERE id = ${CUS_ID}`)
  check('暂停落库：blocked=true 且原因写入', dbBlocked.startsWith('true|') && dbBlocked.includes('欠款催收中'), dbBlocked)

  // ---------------------------------------------------------------- 4 销售订单页提示（D5）
  await goto('/sales/orders')
  await page.getByRole('button', { name: /新建/ }).first().click()
  await page.waitForTimeout(800)
  const dlg = page.locator('.el-dialog:visible').first()
  await dlg.waitFor({ state: 'visible', timeout: 5000 })
  const cusSelect = dlg.locator('.el-form .el-select').first()
  await cusSelect.click()
  await page.waitForTimeout(400)
  const combo = cusSelect.locator('input[role="combobox"]')
  const ddId = await combo.getAttribute('aria-controls')
  const dd = ddId ? page.locator(`#${ddId}`) : page.locator('.el-select-dropdown:visible').last()
  const opt = dd.locator('.el-select-dropdown__item', { hasText: CUS_CODE }).first()
  await opt.waitFor({ state: 'visible', timeout: 5000 })
  const optText = (await opt.innerText()).trim()
  check('客户下拉选项上标出「（已暂停发货）」', optText.includes('已暂停发货'), optText)
  await opt.click()
  await page.waitForTimeout(600)
  const warn = (await dlg.locator('.admission-warn').innerText().catch(() => '')).replace(/\s+/g, ' ')
  check('选中已暂停客户后出现「保存会被拒绝」提示行',
    warn.includes('已暂停发货') && warn.includes('保存会被拒绝'), warn.slice(0, 160))
  await dlg.locator('.el-dialog__headerbtn').click().catch(() => {})
  await page.waitForTimeout(400)

  // ---------------------------------------------------------------- 5 恢复发货（四列清空）
  await goto(ROUTE + '?keyword=' + CUS_CODE)
  await page.waitForTimeout(900)
  await rowOf(CUS_CODE).getByRole('button', { name: '恢复发货' }).click()
  await page.waitForTimeout(500)
  await boxConfirm()
  await page.waitForTimeout(700)
  tags = await tagTexts(rowOf(CUS_CODE))
  const backToBlockBtn = await rowOf(CUS_CODE).getByRole('button', { name: '暂停发货' }).count()
  check('恢复发货后「暂停发货」标签消失，按钮回到「暂停发货」',
    !tags.includes('暂停发货') && tags.includes('启用') && backToBlockBtn === 1,
    `tags=${tags.join('/')} btn=${backToBlockBtn}`)
  const dbClean = psql(`SELECT blocked || '|' || COALESCE(block_reason,'NULL') || '|' || COALESCE(blocked_at::text,'NULL')
                          || '|' || COALESCE(blocked_by::text,'NULL') FROM base_customer WHERE id = ${CUS_ID}`)
  check('恢复落库：blocked=false 且 reason/at/by 三列清空（坑 61）', dbClean === 'false|NULL|NULL|NULL', dbClean)

  // ---------------------------------------------------------------- 6 停用 / 启用互斥
  await rowOf(CUS_CODE).getByRole('button', { name: '停用' }).click()
  await page.waitForTimeout(500)
  await boxConfirm()
  await page.waitForTimeout(700)
  tags = await tagTexts(rowOf(CUS_CODE))
  const hasEnable = await rowOf(CUS_CODE).getByRole('button', { name: '启用' }).count()
  const hasDisable = await rowOf(CUS_CODE).getByRole('button', { name: '停用' }).count()
  check('停用后状态列变「停用」，操作列只剩「启用」按钮（停用/启用互斥）',
    tags.includes('停用') && hasEnable === 1 && hasDisable === 0,
    `tags=${tags.join('/')} enable=${hasEnable} disable=${hasDisable}`)

  await rowOf(CUS_CODE).getByRole('button', { name: '启用' }).click()
  await page.waitForTimeout(900)
  tags = await tagTexts(rowOf(CUS_CODE))
  check('点「启用」后状态回到「启用」', tags.includes('启用') && !tags.includes('停用'), `tags=${tags.join('/')}`)

  // ---------------------------------------------------------------- 7 后门：编辑弹窗整行回填不改准入字段
  psql(`UPDATE base_customer SET blocked = TRUE, block_reason = 'e2e 后门基线', status = 'DISABLED' WHERE id = ${CUS_ID}`)
  await refreshList()
  await rowOf(CUS_CODE).getByRole('button', { name: '编辑' }).click()
  await page.waitForTimeout(700)
  const editDlg = page.locator('.el-dialog:visible').first()
  await editDlg.waitFor({ state: 'visible', timeout: 5000 })
  const remarkInput = editDlg.locator('.el-form-item', { hasText: '备注' }).locator('input, textarea').first()
  await remarkInput.fill('e2e 编辑后门检查')
  await editDlg.getByRole('button', { name: '保存' }).click()
  await page.waitForTimeout(1200)
  const afterEdit = psql(`SELECT status || '|' || blocked || '|' || COALESCE(block_reason,'NULL')
                            || '|' || COALESCE(remark,'NULL') FROM base_customer WHERE id = ${CUS_ID}`)
  check('编辑档案提交后 status / blocked / block_reason 不被整行回填带改（只剩 remark 生效）',
    afterEdit === 'DISABLED|true|e2e 后门基线|e2e 编辑后门检查', afterEdit)

  // 复位，避免污染后续脚本
  psql(`UPDATE base_customer SET status='ENABLED', blocked=FALSE, block_reason=NULL WHERE id = ${CUS_ID}`)

  // ---------------------------------------------------------------- 8 无 pageerror / 无失败响应
  check('无 pageerror / console.error（await 全带 catch，坑 242）', errors.length === 0, errors.slice(0, 3).join(' | '))
  check('无 5xx、无 code≠0 响应', badApi.length === 0, badApi.slice(0, 3).join(' | '))

  await page.screenshot({ path: `${SHOTS}/customer-admission.png`, fullPage: true }).catch(() => {})
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + String(e && e.message || e).slice(0, 400))
} finally {
  await ctx.close()
  await browser.close()
  cleanup()
  console.log(`\n== M139 e2e: ${pass} 通过 / ${fail} 失败 ==`)
  process.exit(fail === 0 ? 0 : 1)
}
