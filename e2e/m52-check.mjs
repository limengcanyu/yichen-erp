import { chromium } from 'playwright-core'

// M52 回归：现金流量表新增「间接法（净利润调节表）」tab。
// 关键断言：两个 tab 都能渲染、间接法固定 8 行、小计行加粗、勾稽条差额为 0、
// 「与直接法一致」绿标、净利润与直接法经营净额数字正确、无黄条、页脚口径写明不倒挤。
const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1560, height: 1180 } })
page.on('pageerror', e => errors.push('pageerror: ' + e.message))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
const flowCalls = []
page.on('response', async r => {
  if (r.url().includes('/reports/cash-flow')) flowCalls.push(r.url())
  if (!r.url().includes('/api/')) return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${r.url().split('/api')[1].slice(0, 70)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const num = (s) => {
  const t = String(s).trim()
  if (!/[\d]/.test(t)) return 0
  const n = Number(t.replace(/[^\d.-]/g, ''))
  return t.includes('(') ? -n : n
}
/** 当前 tab 的表格行（页面只有一个 .flow 可见） */
const rowCount = () => page.locator('.flow tbody tr').count()
const cellText = async (i, col) =>
  (await page.locator('.flow tbody tr').nth(i).locator('td').nth(col).innerText()).replace(/\s+/g, ' ')

try {
  // ---- 登录 ----
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })
  await page.waitForTimeout(1000)
  check('登录成功', !page.url().includes('/login'), page.url())

  // ---- 打开现金流量表 ----
  await page.goto(BASE + '/finance/cash-flow', { waitUntil: 'networkidle' })
  await page.waitForTimeout(2200)
  check('进页面无报错', !errors.some(e => e.includes('10001') || e.includes('截止日')),
    errors.slice(0, 2).join(' | '))
  check('请求带 from（至少一次）', flowCalls.some(u => /from=\d{4}-\d{2}-\d{2}/.test(u)),
    flowCalls.length + ' 次请求')

  // ---- 默认：直接法 tab ----
  const tabs = await page.locator('.el-radio-button__inner').allInnerTexts()
  check('两个 tab 都在', tabs.some(t => t.includes('直接法')) && tabs.some(t => t.includes('间接法')),
    tabs.join(' | '))

  const directRows = await rowCount()
  check('直接法有行（3 节 + 明细）', directRows > 0, `${directRows} 行`)
  const directBody = await page.locator('.flow tbody').innerText()
  check('直接法含三节标题',
    directBody.includes('经营活动') && directBody.includes('投资活动') && directBody.includes('筹资活动'))

  // ---- 切到间接法 ----
  await page.locator('.el-radio-button__inner', { hasText: '间接法' }).click()
  await page.waitForTimeout(600)

  const indRows = await rowCount()
  check('间接法固定 8 行', indRows === 8, `${indRows} 行`)

  const names = []
  for (let i = 0; i < indRows; i++) names.push(await cellText(i, 0))
  const need = ['一、净利润', '折旧', '处置长期资产', '存货的减少', '经营性应收', '经营性应付',
    '其他经营性项目', '经营活动产生的现金流量净额']
  check('含八个关键行', need.every(n => names.some(x => x.includes(n))),
    need.filter(n => !names.some(x => x.includes(n))).join(',') || '全部命中')

  // 小计行样式
  const lastRowClass = await page.locator('.flow tbody tr').nth(indRows - 1).getAttribute('class')
  check('最后一行是小计样式', (lastRowClass || '').includes('grand-row'), lastRowClass || '')

  // ---- 数字：净利润与经营净额 ----
  const netProfit = num(await cellText(0, 1))
  check('净利润行有值（真机 4546.3838）', Math.abs(netProfit - 4546.3838) < 0.01, String(netProfit))

  const opNet = num(await cellText(indRows - 1, 1))
  check('经营活动净额有值（真机 92.5）', Math.abs(opNet - 92.5) < 0.01, String(opNet))

  // ---- 勾稽条 ----
  const recon = (await page.locator('.recon').innerText()).replace(/\s+/g, ' ')
  check('勾稽条含「直接法经营活动净额」', recon.includes('直接法经营活动净额'), recon.slice(0, 90))
  check('勾稽条差额为 0', /差额\s*¥\s*0\.00/.test(recon), recon)
  check('两法净额数字相同', recon.match(/¥\s*92\.50/g)?.length >= 2, recon)

  // ---- 状态标 ----
  const flags = await page.locator('.flag').allInnerTexts()
  check('显示「与直接法一致」绿标', flags.some(t => t.includes('与直接法一致')), flags.join(' | '))

  // ---- 黄条：真机自洽时不应出现 ----
  const alerts = await page.locator('.unmapped').count()
  check('无差额/无未映射科目时不显示黄条', alerts === 0, `${alerts} 个提示条`)

  // ---- 页脚口径 ----
  const foot = (await page.locator('.el-alert').last().innerText()).replace(/\s+/g, ' ')
  check('页脚写明「不做倒挤」与「结转不参与」',
    foot.includes('不做倒挤') && foot.includes('结转'), foot.slice(0, 140))

  // ---- 切回直接法仍正常 ----
  await page.locator('.el-radio-button__inner', { hasText: '直接法' }).click()
  await page.waitForTimeout(500)
  const backRows = await rowCount()
  check('切回直接法仍有三节', backRows > 0 && (await page.locator('.flow tbody').innerText()).includes('经营活动'),
    `${backRows} 行`)
} catch (e) {
  fail++
  console.log('[FAIL] 脚本异常：' + e.message)
} finally {
  if (errors.length) {
    console.log('\n--- 页面/接口错误 ---')
    errors.slice(0, 8).forEach(e => console.log('  ' + e))
  }
  await page.screenshot({ path: 'e2e/m52-cashflow.png', fullPage: true }).catch(() => {})
  await browser.close()
}

console.log(`\n通过 ${pass} 项，失败 ${fail} 项`)
process.exit(fail === 0 ? 0 : 1)
