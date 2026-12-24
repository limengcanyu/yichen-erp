import { chromium } from 'playwright-core'

// M69 回归：序列号检验结论判定联动冻结（yichen-erp/docs/serial-inspection-design.md）
// 关键断言：
//  1) 列表多了「检验结论」列，且「生产日期/保修到期」已合成一列（列宽预算，坑 43/59）
//  2) 点「判定」弹出判定弹窗，选「不合格」出现红色告警条
//  3) 不合格不写原因点确定被前端拦住（弹窗不关）
//  4) 填原因后该件档案状态自动变「冻结」，检验结论标签变红，悬浮能看到说明与判定日期
//  5) 解冻一件判了不合格的货，弹的是带输入框的 prompt（不是普通确认框），空原因走不过去
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'
const TARGET = process.env.M69_SN || 'SN2026-A002'
const NOTE = 'M69 回归：IQC-20261224-009 外观划伤'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1200 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 80)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

const rowOf = async () => page.locator('.el-table__row', { hasText: TARGET }).first()

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(800)

  // ---- 序列号档案页 ----
  await page.goto(BASE + '/base/serials', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1200)

  const heads = flat(await page.locator('.el-table__header').first().innerText())
  check('表头有「检验结论」列', heads.includes('检验结论'), heads.slice(0, 120))
  check('「生产/保修」已合并为一列', heads.includes('生产/保修') && !heads.includes('生产日期'), heads.slice(0, 120))

  await page.fill('input[placeholder="序列号"]', TARGET)
  await page.keyboard.press('Enter')
  await page.waitForTimeout(1200)
  let row = await rowOf()
  check(`序列号 ${TARGET} 在列表里`, (await row.count()) > 0, '')
  check('初始检验结论是「未检」', flat(await row.innerText()).includes('未检'), flat(await row.innerText()).slice(0, 80))

  // ---- 判定：选「不合格」看告警条 ----
  await row.locator('button', { hasText: '判定' }).first().click()
  await page.waitForTimeout(700)
  let dialog = page.locator('.el-dialog:visible').first()
  check('弹窗标题带序列号', flat(await dialog.innerText()).includes('检验结论') && flat(await dialog.innerText()).includes(TARGET),
    flat(await dialog.innerText()).slice(0, 40))

  await dialog.locator('label:has-text("不合格")').first().click()
  await page.waitForTimeout(500)
  const alertText = flat(await dialog.innerText())
  check('选「不合格」出现自动冻结告警', alertText.includes('会自动冻结'), alertText.slice(0, 80))

  // ---- 不写原因点确定：前端拦住 ----
  await dialog.locator('button:has-text("确定")').first().click()
  await page.waitForTimeout(700)
  const warn = page.locator('.el-message--warning')
  check('不合格不写原因被拦（提示必须写原因）',
    (await warn.count()) > 0 && flat(await warn.first().innerText()).includes('必须写清原因'),
    (await warn.count()) > 0 ? flat(await warn.first().innerText()) : '无提示')
  check('被拦时弹窗没有关掉', (await dialog.count()) > 0, '')
  await page.screenshot({ path: 'e2e/m69-01-failed-no-note.png' })

  // ---- 写原因后判定成功：结论红色 + 档案自动冻结 ----
  await dialog.locator('textarea').first().fill(NOTE)
  await dialog.locator('button:has-text("确定")').first().click()
  await page.waitForTimeout(1500)
  const okToast = page.locator('.el-message--success')
  check('提示「已判不合格，该件已冻结」',
    (await okToast.count()) > 0 && flat(await okToast.first().innerText()).includes('已判不合格'),
    (await okToast.count()) > 0 ? flat(await okToast.first().innerText()) : '无成功提示')

  row = await rowOf()
  const rowText = flat(await row.innerText())
  check('检验结论标签变「不合格」', rowText.includes('不合格'), rowText.slice(0, 100))
  check('档案状态自动变「冻结」', rowText.includes('冻结'), rowText.slice(0, 100))

  // ---- 悬浮看得到说明与判定日期 ----
  await row.locator('.el-tag', { hasText: '不合格' }).first().hover()
  await page.waitForTimeout(900)
  const tips = page.locator('.el-popper:visible')
  const tipText = (await tips.count()) > 0 ? flat(await tips.first().innerText()) : ''
  check('悬浮提示带不合格说明', tipText.includes(flat(NOTE)), tipText.slice(0, 80))
  check('悬浮提示带判定日期', /\d{4}-\d{2}-\d{2}/.test(tipText), tipText.slice(0, 80))
  await page.screenshot({ path: 'e2e/m69-02-failed-frozen-row.png' })

  // ---- 解冻不合格件：必须是带输入框的 prompt ----
  await row.locator('button', { hasText: '解冻' }).first().click()
  await page.waitForTimeout(700)
  const box = page.locator('.el-message-box:visible').first()
  const boxText = flat(await box.innerText())
  check('解冻弹窗点明「不合格件」', boxText.includes('不合格件'), boxText.slice(0, 40))
  const input = box.locator('input:visible').first()
  check('解冻弹窗带放行原因输入框', (await input.count()) > 0, '')

  await box.locator('button:has-text("确定")').first().click()
  await page.waitForTimeout(700)
  const boxErr = box.locator('.el-message-box__errormsg')
  check('空原因点确定被拦',
    (await boxErr.count()) > 0 && flat(await boxErr.innerText()).includes('必须填写原因'),
    (await boxErr.count()) > 0 ? flat(await boxErr.innerText()) : '无错误提示')
  await page.screenshot({ path: 'e2e/m69-03-unfreeze-need-reason.png' })

  await input.fill('M69 回归：让步接收，技术部特批')
  await box.locator('button:has-text("确定")').first().click()
  await page.waitForTimeout(1500)
  row = await rowOf()
  const afterText = flat(await row.innerText())
  check('解冻后档案回「可用」', afterText.includes('可用'), afterText.slice(0, 100))
  check('解冻不会把检验结论改掉（仍「不合格」）', afterText.includes('不合格'), afterText.slice(0, 100))
  await page.screenshot({ path: 'e2e/m69-04-unfrozen-still-failed.png' })
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常 → ' + e.message)
} finally {
  check('全程无接口异常（code≠0）', errors.filter(x => x.startsWith('api')).length === 0,
    errors.filter(x => x.startsWith('api')).slice(0, 2).join(' | '))
  check('全程无 pageerror', errors.filter(x => x.startsWith('pageerror')).length === 0,
    errors.filter(x => x.startsWith('pageerror')).slice(0, 2).join(' | '))
  console.log(`\n===== ${pass} OK / ${fail} FAIL =====`)
  await browser.close()
}
