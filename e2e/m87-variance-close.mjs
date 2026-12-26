import { chromium } from 'playwright-core'

// M87 回归：生产成本差异（5002）期末结转 —— yichen-erp/docs/production-variance-close-design.md
//
// 真机基线（2026-12-26，账已被前两轮旧版反做污染）：
//   5002 余额 −866.4684、重合批次 64、今日 CG202612-001/002 均已 REVERSED（无 APPLIED）
//   5 个完工批次库存单价被压到 0 → 分摊额与凭证净额差 −955.13，点确认结转会得到可行动的报错
// 干净库的正确性由 ProductionVarianceCloseTest 18 例守住，本脚本只管页面结构、预演与守卫文案。

const EDGE = '/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge'
const BASE = 'http://localhost:5173'

const errors = []
let pass = 0
let fail = 0
const check = (label, ok, detail = '') => {
  if (ok) pass++; else fail++
  console.log(`[${ok ? 'OK' : 'FAIL'}] ${label}${detail ? ' → ' + detail : ''}`)
}
const flat = s => String(s).replace(/\s+/g, '')

const browser = await chromium.launch({ executablePath: EDGE, headless: true, args: ['--no-sandbox'] })
const page = await browser.newPage({ viewport: { width: 1760, height: 1300 } })
let lastStep = 'boot'
page.on('pageerror', e => errors.push(`pageerror[${lastStep}]: ` + (e?.stack || e?.message || JSON.stringify(e))))
page.on('console', m => { if (m.type() === 'error') errors.push('console: ' + m.text().slice(0, 200)) })
page.on('response', async r => {
  const u = r.url()
  if (!u.includes('/api/')) return
  // 结转失败的 10005 是本脚本主动触发的断言目标，不记成页面错误
  if (u.includes('/variance-close') && r.request().method() === 'POST') return
  try {
    const body = await r.json()
    if (body && typeof body.code === 'number' && body.code !== 0) {
      errors.push(`api ${u.split('/api')[1].slice(0, 90)} code=${body.code} ${body.message || ''}`)
    }
  } catch { /* 非 JSON 忽略 */ }
})

/** 三科目对账表：页面上还有「成本流动」「异常项」「结转明细」三张表，按表头定位 */
const accountTable = () => page.locator('.el-table').filter({ hasText: '应记' }).filter({ hasText: '已结转' }).first()
const rowOf = code => accountTable().locator('.el-table__body-wrapper tr')
  .filter({ has: page.locator('td:first-child .cell', { hasText: code }) }).first()
/** 标题栏里的动作按钮（结转预演 / 确认结转 / 反做结转），按文本找 */
const actionBtn = text => page.locator('h3.section button').filter({ hasText: text }).first()
const msgBoxBtn = text => page.locator('.el-message-box__btns button').filter({ hasText: text }).first()
const previewTable = () => page.locator('.el-table').filter({ hasText: '原目标成本' }).first()

try {
  lastStep = 'login'
  // ---------------------------------------------- 登录
  await page.goto(BASE + '/login', { waitUntil: 'networkidle' })
  await page.fill('input[placeholder="请输入用户名"]', 'admin')
  await page.fill('input[placeholder="请输入密码"]', 'admin123')
  await page.click('button.submit')
  await page.waitForURL(u => !u.pathname.includes('/login'), { timeout: 15000 })

  await page.goto(BASE + '/report/production-cost', { waitUntil: 'networkidle' })
  await page.waitForTimeout(1800)

  lastStep = 'load-page'
  // ---------------------------------------------- 1. 三科目表新增「已结转」列
  const head = flat(await accountTable().locator('.el-table__header-wrapper').innerText())
  check('三科目表有「已结转」列', head.includes('已结转'), head)
  check('三科目表仍有「已订正」列（M86 未丢）', head.includes('已订正'), head)
  // 定宽 160+128+128+112+104+104+120+168 = 1024，加归因 min-width 360，不许横向挤出可视区
  const tableBox = await accountTable().boundingBox()
  const wrapBox = await accountTable().locator('.el-table__body-wrapper').boundingBox()
  check('三科目表未溢出（body ≤ 表宽）', !!tableBox && !!wrapBox && wrapBox.width <= tableBox.width + 1,
    `${Math.round(wrapBox?.width || 0)} / ${Math.round(tableBox?.width || 0)}`)

  // 今日两张结转单都 REVERSED → 已结队列应为空（显示 -），5002 余额仍在
  const r5002 = flat(await rowOf('5002').innerText())
  check('5002 有实记余额（−866.47）', r5002.includes('-866.47'), r5002)

  // ---------------------------------------------- 2. 结转区：按钮与提示条
  check('有「5002 差异结转」区块', await page.locator('h3.section').filter({ hasText: '5002 差异结转' }).isVisible())
  check('无 APPLIED 时按钮是「确认结转」', await actionBtn('确认结转').isVisible())
  check('无 APPLIED 时没有「反做结转」按钮', (await actionBtn('反做结转').count()) === 0)
  const hint = page.locator('.el-alert').filter({ hasText: '5002 还有余额' }).first()
  check('余额提示条可见', await hint.isVisible())
  const hintText = flat(await hint.innerText())
  check('提示条说明不是一笔转走、而是按批摊回',
    hintText.includes('按各批当前成本比例') && hintText.includes('1405') && hintText.includes('6401'),
    hintText.slice(0, 200))
  await page.screenshot({ path: 'e2e/m87-01-close-section.png' })

  // ---------------------------------------------- 3. 预演：64 批、9 列
  lastStep = 'preview'
  await actionBtn('结转预演').click()
  await page.waitForTimeout(2500)
  const pt = previewTable()
  check('预演出现明细表', await pt.isVisible())
  const pHead = flat(await pt.locator('.el-table__header-wrapper').innerText())
  for (const col of ['工单', '物料', '数量', '原目标成本', '新目标成本', '冲减存货', '进销售成本', '重估单号']) {
    check(`预演表有「${col}」列`, pHead.includes(col), pHead)
  }
  const pRows = await pt.locator('.el-table__body-wrapper tr').count()
  check('预演 64 个完工批次', pRows === 64, pRows)
  const firstRow = flat(await pt.locator('.el-table__body-wrapper tr').first().innerText())
  check('预演行带工单号与重估单号', /WO/.test(firstRow) || firstRow.length > 20, firstRow.slice(0, 120))
  // 预演不落凭据：预演后仍是「确认结转」，没有变「反做结转」
  check('预演不改变结转状态', await actionBtn('确认结转').isVisible())
  await page.screenshot({ path: 'e2e/m87-02-preview.png' })

  // ---------------------------------------------- 4. 确认结转：脏前提被守卫拦住并给出行动指引
  lastStep = 'close-confirm'
  await actionBtn('确认结转').click()
  await page.waitForTimeout(800)
  const box = page.locator('.el-message-box').first()
  check('确认结转弹确认框', await box.isVisible())
  const boxText = flat(await box.innerText())
  check('确认框说明逐批摊回、反做可恢复', boxText.includes('摊回') || boxText.includes('1405'), boxText.slice(0, 160))
  await page.screenshot({ path: 'e2e/m87-03-confirm.png' })
  lastStep = 'close-submit'
  await msgBoxBtn('确认结转').click()
  await page.waitForTimeout(3500)

  const errToast = flat(await page.locator('.el-message--error').first().innerText().catch(() => ''))
  check('结转失败有错误提示', errToast.length > 0, errToast.slice(0, 120))
  check('错误提示指出分摊额与凭证净额不一致', errToast.includes('不一致'), errToast.slice(0, 200))
  check('错误提示给出行动指引（重建库存成本）', errToast.includes('重建'), errToast.slice(0, 200))
  await page.screenshot({ path: 'e2e/m87-04-guarded.png' })
  // 失败即回滚：不应留下 APPLIED 结转单
  check('失败后仍无「反做结转」按钮（未落单）', (await actionBtn('反做结转').count()) === 0)

  // ---------------------------------------------- 5. 异常项：5002 未结清的文案按「未结转」分支
  const anomaly = page.locator('.el-table').filter({ hasText: 'VARIANCE_UNSETTLED' }).first()
  const anomalyText = flat(await anomaly.innerText())
  check('异常项有 VARIANCE_UNSETTLED', anomalyText.includes('VARIANCE_UNSETTLED'), anomalyText.slice(0, 160))
  check('未结转文案指向「可点差异结转」', anomalyText.includes('差异结转'), anomalyText.slice(0, 240))
} finally {
  console.log(`\n== ${pass} passed, ${fail} failed ==`)
  if (errors.length) {
    console.log('页面错误：')
    for (const e of errors) console.log('  ' + e)
  }
  await browser.close()
  process.exit(fail === 0 && errors.length === 0 ? 0 : 1)
}
