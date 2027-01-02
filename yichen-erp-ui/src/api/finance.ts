import request from './request'

export interface FinVoucher {
  id?: string
  docNo?: string
  voucherDate?: string
  bizType?: string
  bizNo?: string
  totalDebit?: number
  totalCredit?: number
  status?: string
  auditTime?: string
  remark?: string
}

export interface VoucherLine {
  id?: string
  lineNo?: number
  summary?: string
  subjectCode?: string
  subjectName?: string
  debitAmount?: number
  creditAmount?: number
}

export interface SubjectBalanceRow {
  subjectCode?: string
  subjectName?: string
  category?: string
  /** 期初余额：查询起始日之前的累计 */
  openingBalance?: number
  /** 本期借方发生额 */
  debitTotal?: number
  /** 本期贷方发生额 */
  creditTotal?: number
  /** 期末余额 = 期初 ± 本期净发生额 */
  balance?: number
}

export function listVouchers(params: {
  pageNum: number; pageSize: number; keyword?: string; bizType?: string; status?: string
}) {
  return request.get('/v1/finance/vouchers', { params })
}

export function getVoucher(id: string | number) {
  return request.get(`/v1/finance/vouchers/${id}`)
}

export function voidVoucher(id: string | number) {
  return request.post(`/v1/finance/vouchers/${id}/void`)
}

export function subjectBalance(params: { from?: string; to?: string }) {
  return request.get('/v1/finance/reports/subject-balance', { params })
}

// ---------------- 期初余额（M34） ----------------

export interface OpeningLine {
  subjectCode?: string
  subjectName?: string
  category?: string
  debitAmount?: number
  creditAmount?: number
}

export interface OpeningBalance {
  exists?: boolean
  period?: string
  voucherDate?: string
  voucherNo?: string
  totalAmount?: number
  lineCount?: number
  laterVoucherCount?: number
  lines?: OpeningLine[]
}

export interface OpeningSubject {
  code: string
  name: string
  category: string
}

export function getOpening() {
  return request.get('/v1/finance/opening')
}

/** 可录期初的科目（资产/负债/所有者权益，已启用） */
export function listOpeningSubjects(): Promise<OpeningSubject[]> {
  return request.get('/v1/finance/opening/subjects')
}

export function saveOpening(payload: { period: string; lines: { subjectCode: string; debitAmount?: number; creditAmount?: number }[] }) {
  return request.post('/v1/finance/opening', payload)
}

// ---------------- 应收应付 ----------------

export interface ArapRecord {
  id?: string
  docNo?: string
  customerId?: string
  supplierId?: string
  bizNo?: string
  amount?: number
  settledAmount?: number
  invoicedAmount?: number
  dueDate?: string
  status?: string
  remark?: string
  /** M84 业务员：建单时快照，改客户归属不回溯 */
  salesmanId?: string
  salesmanName?: string
  // ---- M85 催收概况（列表回填，不落库；promiseStatus 是算出来的，随时会变）----
  collectCount?: number
  lastCollectDate?: string
  promiseDate?: string
  promiseAmount?: number
  /** NONE / PENDING / KEPT / BROKEN */
  promiseStatus?: string
  /** PENDING → 还剩几天；BROKEN → 已超几天；其余 null */
  promiseDays?: number | null
}

export interface Settlement {
  id?: string
  docNo?: string
  settleType?: string
  targetId?: string
  amount?: number
  settleDate?: string
  method?: string
  remark?: string
  /** NORMAL / REVERSED（作废后置 REVERSED，行仍保留） */
  status?: string
  /** 对应凭证号（未记账为 null） */
  voucherDocNo?: string
  /** 凭证状态 POSTED / VOID（未记账为 null） */
  voucherStatus?: string
  /** 红冲凭证号（未作废为 null） */
  reversalDocNo?: string
}

export interface BackfillResult {
  total?: number
  posted?: number
  existed?: number
  skippedPeriodClosed?: number
  failed?: number
  messages?: string[]
}

// ---------------- 利润表（M51） ----------------

/** 行性质：NORMAL 普通行 / SUBTOTAL 小计行（营业利润·利润总额·净利润） */
export type ProfitRowKind = 'NORMAL' | 'SUBTOTAL'

export interface ProfitStatementRow {
  key: string
  name: string
  kind?: ProfitRowKind
  /** 缩进层级：1 主项、2 「其中」明细 */
  level?: number
  subtotal?: boolean
  /** 本期金额（区间内发生额，收入为正、费用为负，小计行是净额） */
  current: number
  /** 本年累计（1/1 ~ 截止日） */
  ytd: number
}

export interface UnmappedSubject {
  subjectCode?: string
  subjectName?: string
  category?: string
  /** 展示金额（费用类为正数），方向看 category */
  current?: number
  ytd?: number
}

export interface ProfitStatementMetrics {
  revenue?: number
  revenueYtd?: number
  cost?: number
  costYtd?: number
  grossProfit?: number
  grossProfitYtd?: number
  /** 毛利率（%），无分母时为 null */
  grossMargin?: number | null
  grossMarginYtd?: number | null
  operatingProfit?: number
  operatingProfitYtd?: number
  netProfit?: number
  netProfitYtd?: number
  netMargin?: number | null
  netMarginYtd?: number | null
}

export interface ProfitStatement {
  from?: string
  to?: string
  yearStart?: string
  rows: ProfitStatementRow[]
  metrics: ProfitStatementMetrics
  /** 映射表里没有的损益科目（有值时把提示条打开） */
  unmapped: UnmappedSubject[]
  /** 无未映射科目 */
  balanced?: boolean
}

export function listReceivables(params: {
  pageNum: number; pageSize: number; customerId?: string; status?: string; keyword?: string
}) {
  return request.get('/v1/finance/receivables', { params })
}

/**
 * 补录未分派应收的业务员（M84）。
 * <p>只允许「没人认领 → 某人」，已归属的会被 30002 拒绝；本轮页面上不放入口，
 * 留给数据治理脚本 / 后续迭代。保留在这里是为了契约完整。
 */
export function updateReceivableSalesman(id: string | number, salesmanId: string) {
  return request.put(`/v1/finance/receivables/${id}/salesman`, { salesmanId })
}

export function listPayables(params: {
  pageNum: number; pageSize: number; supplierId?: string; status?: string; keyword?: string
}) {
  return request.get('/v1/finance/payables', { params })
}

export function settleReceivable(id: string | number, data: {
  amount: number; settleDate?: string; method?: string; remark?: string
}) {
  return request.post(`/v1/finance/receivables/${id}/settle`, data)
}

export function settlePayable(id: string | number, data: {
  amount: number; settleDate?: string; method?: string; remark?: string
}) {
  return request.post(`/v1/finance/payables/${id}/settle`, data)
}

/** 历史核销补账：幂等，已关账期间会跳过并计数 */
export function backfillSettlements() {
  return request.post('/v1/finance/settlements/backfill')
}

export function listSettlements(params: { settleType: string; targetId: string }) {
  return request.get('/v1/finance/settlements', { params })
}

/** 作废一笔核销：出红冲凭证 + 回退应收/应付已核销金额（M45） */
export function reverseSettlement(id: string | number) {
  return request.post(`/v1/finance/settlements/${id}/reverse`)
}

// ---------------- 催收记录与承诺还款（M85） ----------------

export interface CollectionLog {
  id?: string
  receivableId?: string
  receivableDocNo?: string
  customerId?: string
  customerName?: string
  collectDate?: string
  method?: string
  /** 方式中文名，后端已给，前端不再维护第二份字典 */
  methodLabel?: string
  contact?: string
  content?: string
  promiseDate?: string
  promiseAmount?: number
  /** NONE / PENDING / KEPT / BROKEN —— 算出来的，不落库 */
  promiseStatus?: string
  /** PENDING=还剩几天；BROKEN=已过期几天；KEPT/NONE=null */
  promiseDays?: number | null
  nextFollowDate?: string
  collectorId?: string
  collectorName?: string
  remark?: string
  createdTime?: string
}

export interface CollectionLogRequest {
  receivableId: string
  collectDate: string
  method: string
  contact?: string
  content?: string
  promiseDate?: string
  promiseAmount?: number
  nextFollowDate?: string
  remark?: string
}

export interface CollectionFollowUpRow {
  /** BROKEN / DUE_SOON / NEVER */
  kind: string
  receivableId: string
  docNo?: string
  customerId?: string
  customerName?: string
  amount?: number
  outstanding?: number
  dueDate?: string
  overdueDays?: number
  promiseDate?: string
  promiseAmount?: number
  promiseOverdueDays?: number | null
  lastCollectDate?: string
  collectCount?: number
}

export interface CollectionFollowUpResult {
  rows: CollectionFollowUpRow[]
  /** 三类合计真实条数（不是 rows.length，列表会截断） */
  total: number
  brokenCount: number
  dueSoonCount: number
  neverCount: number
  truncated: boolean
}

/** 某张应收 / 某个客户的催收历史（二选一，都不传返回空） */
export function listCollections(params: { receivableId?: string; customerId?: string }) {
  return request.get('/v1/finance/collections', { params }) as unknown as Promise<CollectionLog[]>
}

export function createCollection(data: CollectionLogRequest) {
  return request.post('/v1/finance/collections', data) as unknown as Promise<CollectionLog>
}

/** 只改描述性四个字段；日期/方式/承诺是事实，改不了 */
export function updateCollection(id: string | number, data: {
  contact?: string; content?: string; nextFollowDate?: string; remark?: string
}) {
  return request.put(`/v1/finance/collections/${id}`, data) as unknown as Promise<CollectionLog>
}

export function deleteCollection(id: string | number) {
  return request.delete(`/v1/finance/collections/${id}`)
}

/** 待跟进清单：承诺违约 / 承诺即将到期 / 逾期从未催收 */
export function collectionFollowUp(params?: { dueSoonDays?: number; keyword?: string; limit?: number }) {
  return request.get('/v1/finance/collections/follow-up', { params }) as unknown as Promise<CollectionFollowUpResult>
}

/** 利润表（M51）：期间发生额口径，固定 21 行 + 本期/本年累计两列 */
export function profitReport(params: { from?: string; to?: string }) {
  return request.get('/v1/finance/reports/profit', { params })
}

// ---------------- 资产负债表（M35-A） ----------------

export interface BalanceSheetRow {
  section?: 'ASSET' | 'LIABILITY' | 'EQUITY'
  /** 展示分组（M53）：CURRENT / NON_CURRENT / EQUITY。只用来插分组标题，不参与计算 */
  subSection?: 'CURRENT' | 'NON_CURRENT' | 'EQUITY'
  level?: number
  name?: string
  /** 明细行由哪些科目组成，如 "1001,1002" */
  codes?: string
  endAmount?: number
  beginAmount?: number
  /** 小计行（流动资产合计 / 非流动资产合计 / 流动负债合计 / 非流动负债合计） */
  summary?: boolean
  total?: boolean
}

export interface BalanceUnmappedRow {
  code?: string
  name?: string
  category?: string
  endAmount?: number
  beginAmount?: number
}

export interface BalanceSheetView {
  date?: string
  beginDate?: string
  rows?: BalanceSheetRow[]
  unmapped?: BalanceUnmappedRow[]
  totalAssets?: number
  totalLiabilities?: number
  totalEquity?: number
  totalLiabEquity?: number
  diff?: number
  balanced?: boolean
}

export function balanceSheet(params: { date?: string }) {
  return request.get('/v1/finance/reports/balance-sheet', { params })
}

// ---------------- 发票管理 ----------------

/** 发票明细行（M12-K-B）：进项按入库行开票时生成 */
export interface InvoiceItem {
  id?: string
  invoiceId?: string
  lineNo?: number
  receiveItemId?: string
  orderItemId?: string
  materialId?: string
  quantity?: number
  price?: number
  amount?: number
}

/** 可开票的入库行（GET /v1/finance/invoices/receive-lines） */
export interface ReceiveLine {
  receiveItemId: string
  orderItemId?: string
  materialId: string
  quantity: number
  price: number
  invoicedQty: number
}

export interface InvoiceRecord {
  id?: string
  docNo?: string
  invoiceType?: 'OUTPUT' | 'INPUT'
  /** 方向：NORMAL 正常票 / RED 红字票（M46） */
  direction?: 'NORMAL' | 'RED'
  /** 红字对应的原发票 */
  originalInvoiceId?: string
  originalDocNo?: string
  /** 红字挂的退货单类型与 id */
  sourceBizType?: string
  sourceBizId?: string
  /** 是否红字票（后端 isRed(); 序列化为 red） */
  red?: boolean
  targetId?: string
  sourceNo?: string
  partnerId?: string
  invoiceNo?: string
  invoiceTitle?: string
  taxNo?: string
  invoiceDate?: string
  amount?: number
  /** 本票采购价差（M104）：正 = 发票高于入库、负 = 低于入库、0 = 未结清或无差异 */
  priceDiffAmount?: number
  status?: 'DRAFT' | 'ISSUED' | 'VOID'
  issuedTime?: string
  voidTime?: string
  /** 进项发票：来源采购订单号（后端两跳回填） */
  purchaseOrderNo?: string
  /** 明细行（详情接口返回） */
  items?: (InvoiceItem & { originalItemId?: string })[]
  remark?: string
}

export function listInvoices(params: {
  pageNum: number; pageSize: number; invoiceType?: string; status?: string; keyword?: string; targetId?: string
  purchaseOrderNo?: string; direction?: 'NORMAL' | 'RED' | 'ALL'
}) {
  return request.get('/v1/finance/invoices', { params })
}

export function getInvoice(id: string | number) {
  return request.get(`/v1/finance/invoices/${id}`)
}

export function createInvoice(data: {
  invoiceType: 'OUTPUT' | 'INPUT'; targetId: string; amount?: number; remark?: string
  items?: { receiveItemId: string; quantity: number; price?: number }[]
}) {
  return request.post('/v1/finance/invoices', data)
}

/** 按入库行开票的候选行（进项，M12-K-B） */
export function listInvoiceReceiveLines(payableId: string) {
  return request.get('/v1/finance/invoices/receive-lines', { params: { payableId } })
}

export function issueInvoice(id: string | number, data: {
  invoiceNo: string; invoiceTitle?: string; taxNo?: string; invoiceDate?: string
  /** 少开结清（M104）：本次开票额小于剩余可开票额时显式声明差额不再开票，差额入 1404 */
  finalSettle?: boolean
}) {
  return request.post(`/v1/finance/invoices/${id}/issue`, data)
}

export function voidInvoice(id: string | number) {
  return request.post(`/v1/finance/invoices/${id}/void`)
}

/** 建红字发票（M46，POST /v1/finance/invoices/red） */
export function createRedInvoice(data: {
  originalInvoiceId: string
  amount?: number
  remark?: string
  sourceBizType?: string
  sourceBizId?: string
  items?: { originalItemId: string; quantity: number; amount?: number }[]
}) {
  return request.post('/v1/finance/invoices/red', data)
}

// ---------------- 会计期间关账（M32） ----------------

export interface FinPeriod {
  period?: string
  status?: string
  /** 结转损益状态：NONE 未结转 / POSTED 已结转 / VOID 已冲销（占位，需反结转才能重结） */
  closingStatus?: string
  closingVoucherNo?: string
  voucherCount?: number
  debitTotal?: number
  creditTotal?: number
  closedBy?: number
  closedTime?: string
  reopenReason?: string
  /** 关账例外放行（M58）：有值说明这次关账带例外签过字 */
  forceReason?: string
  forceBy?: number
  forceTime?: string
  canReopen?: boolean
  remark?: string
}

export function listPeriods() {
  return request.get('/v1/finance/periods')
}

export function closePeriod(period: string, remark?: string, force?: boolean, forceReason?: string) {
  return request.post(`/v1/finance/periods/${period}/close`, { remark, force, forceReason })
}

/** 关账前检查清单（M58）：只看不修，关账时服务端会重跑 */
export interface PeriodCheckItemDetail {
  docNo?: string
  amount?: number
  note?: string
}

export interface PeriodCheckItem {
  code: string
  name: string
  module?: string
  /** BLOCK / WARN */
  severity: string
  passed: boolean
  summary?: string
  amount?: number
  count: number
  items?: PeriodCheckItemDetail[]
  truncated?: boolean
  error?: string
  order?: number
}

export interface PeriodCheckView {
  period: string
  from?: string
  to?: string
  checkable: number
  checked: number
  missingCodes: string[]
  blockCount: number
  warnCount: number
  canClose: boolean
  needForce: boolean
  items: PeriodCheckItem[]
  note?: string
}

export function periodChecks(period: string) {
  return request.get(`/v1/finance/periods/${period}/checks`) as unknown as Promise<PeriodCheckView>
}

export function reopenPeriod(period: string, reason: string) {
  return request.post(`/v1/finance/periods/${period}/reopen`, { reason })
}

// ---------------- 期末结转损益（M33） ----------------

export interface ClosingView {
  period?: string
  closingStatus?: string
  voucherNo?: string
  voucherDate?: string
  totalAmount?: number
  lineCount?: number
}

export function transferProfit(period: string) {
  return request.post(`/v1/finance/periods/${period}/closing`)
}

export function rollbackClosing(period: string) {
  return request.post(`/v1/finance/periods/${period}/closing/rollback`)
}

// ---------------- 年度结转（M35-B） ----------------

export interface YearClosingView {
  year?: number
  /** 该年度 12 月是否已关账 */
  decemberClosed?: boolean
  /** 该年度 12 月是否已结转损益 */
  decemberTransferred?: boolean
  /** 4103 本年利润在该年度末的时点余额（正=盈利，负=亏损；已年结时为当前余额） */
  yearProfit?: number
  closable?: boolean
  /** 不可年结的原因（后端拼好的文案，前端直接显示） */
  blockedReason?: string
  /** NONE 未年结 / POSTED 已年结 */
  status?: string
  voucherNo?: string
  voucherDate?: string
  amount?: number
  lineCount?: number
}

export function listYears(): Promise<YearClosingView[]> {
  return request.get('/v1/finance/years') as unknown as Promise<YearClosingView[]>
}

export function closeYear(year: number) {
  return request.post(`/v1/finance/years/${year}/closing`)
}

export function rollbackYear(year: number) {
  return request.post(`/v1/finance/years/${year}/closing/rollback`)
}

// ---------------- 现金流量表（M36，直接法） ----------------

export interface CashFlowRow {
  item?: string
  /** 本期净额：流入为正、流出为负 */
  amount?: number
}

export interface CashFlowSection {
  /** OPERATING / INVESTING / FINANCING */
  category?: string
  categoryName?: string
  rows?: CashFlowRow[]
  net?: number
}

export interface CashFlowUnmapped {
  subjectCode?: string
  subjectName?: string
  amount?: number
}

export interface CashFlowView {
  from?: string
  to?: string
  sections?: CashFlowSection[]
  /** 现金及现金等价物净增加额（含未归类部分） */
  netIncrease?: number
  openingCash?: number
  closingCash?: number
  diff?: number
  balanced?: boolean
  /** 有现金流但科目未配归类的（金额已计入净增加额，但没进任何项目） */
  unmapped?: CashFlowUnmapped[]
  /** 间接法（净利润调节表），与 sections 是同一次查询的两段结果 */
  indirect?: CashFlowIndirect
}

export interface CashFlowIndirectRow {
  /** NET_PROFIT / DEPRECIATION / DISPOSAL / INVENTORY / AR / AP / OTHER / OPERATING_NET */
  key?: string
  name?: string
  amount?: number
  level?: number
  subtotal?: boolean
}

export interface CashFlowIndirectSubject {
  subjectCode?: string
  subjectName?: string
  amount?: number
}

export interface CashFlowIndirect {
  from?: string
  to?: string
  rows?: CashFlowIndirectRow[]
  netProfit?: number
  /** 间接法推出的经营活动净额 */
  operatingNet?: number
  /** 直接法经营活动净额（对照） */
  directOperatingNet?: number
  diff?: number
  reconciled?: boolean
  otherDetail?: CashFlowIndirectSubject[]
}

export function cashFlow(params: { from: string; to?: string }): Promise<CashFlowView> {
  return request.get('/v1/finance/reports/cash-flow', { params }) as unknown as Promise<CashFlowView>
}

// ---------------- 固定资产（M39） ----------------

export interface FinAsset {
  id?: string
  docNo?: string
  /** DRAFT / IN_USE / DISPOSED */
  status?: string
  assetName?: string
  /** HOUSE / MACHINE / VEHICLE / ELECTRONIC / FURNITURE / OTHER */
  assetCategory?: string
  spec?: string
  deptId?: string
  deptName?: string
  location?: string
  /** PURCHASE / SELF_BUILT / INVEST / DONATE */
  acquireType?: string
  acquireDate?: string
  inServiceDate?: string
  originalValue?: number
  residualRate?: number
  residualValue?: number
  usefulLifeMonths?: number
  depreciationMethod?: string
  monthlyDepreciation?: number
  accumulatedDepreciation?: number
  netBookValue?: number
  supplierId?: string
  supplierName?: string
  voucherNo?: string
  disposalDate?: string
  disposalType?: string
  disposalVoucherNo?: string
  externalNo?: string
  remark?: string
  /** 展示字段：已提月数 / 剩余月数 / 报废时未提月数（不落库） */
  depreciatedMonths?: number
  remainingMonths?: number
  pendingDepreciationMonths?: number
  createdTime?: string
}

export interface FinAssetDepreciation {
  id?: string
  docNo?: string
  assetId?: string
  assetDocNo?: string
  assetName?: string
  /** yyyy-MM */
  period?: string
  depreciationAmount?: number
  accumulatedAfter?: number
  netBookValueAfter?: number
  voucherNo?: string
}

export interface DepreciationRunResult {
  period?: string
  assetCount?: number
  totalAmount?: number
  voucherNo?: string
  voucherId?: string
  /** 未启用（启用日晚于该期）台数 */
  skippedNotStarted?: number
  /** 本期已提过（幂等跳过）台数 */
  skippedAlreadyDone?: number
  /** 已提满台数 */
  skippedFullyDepreciated?: number
}

export interface DepreciationRollbackResult {
  period?: string
  assetCount?: number
  totalAmount?: number
  voucherNo?: string
}

export interface AssetSummaryRow {
  key?: string
  name?: string
  count?: number
  originalValue?: number
  accumulated?: number
  netBookValue?: number
}

export interface AssetSummaryView {
  assetCount?: number
  totalOriginalValue?: number
  totalAccumulated?: number
  totalNetBookValue?: number
  byCategory?: AssetSummaryRow[]
  byDept?: AssetSummaryRow[]
}

export function listAssets(params: {
  pageNum: number
  pageSize: number
  keyword?: string
  assetCategory?: string
  status?: string
  deptId?: string
}) {
  return request.get('/v1/finance/assets', { params })
}

export function assetDetail(id: string | number) {
  return request.get(`/v1/finance/assets/${id}`)
}

export function createAsset(data: FinAsset) {
  return request.post('/v1/finance/assets', data)
}

export function updateAsset(id: string | number, data: FinAsset) {
  return request.put(`/v1/finance/assets/${id}`, data)
}

export function deleteAsset(id: string | number) {
  return request.delete(`/v1/finance/assets/${id}`)
}

export function activateAsset(id: string | number, inServiceDate?: string) {
  return request.post(`/v1/finance/assets/${id}/activate`, { inServiceDate })
}

export function runDepreciation(period: string) {
  return request.post('/v1/finance/assets/depreciation', null, { params: { period } })
}

export function rollbackDepreciation(period: string) {
  return request.post('/v1/finance/assets/depreciation/rollback', null, { params: { period } })
}

export function listAssetDepreciation(period: string) {
  return request.get('/v1/finance/assets/depreciation', { params: { period } })
}

export function disposeAsset(id: string | number, disposalDate?: string) {
  return request.post(`/v1/finance/assets/${id}/dispose`, null, { params: { disposalDate } })
}

export function assetSummary() {
  return request.get('/v1/finance/assets/summary')
}

// ---------------------------------------------------------------- 期初往来明细（M55）

export interface OpeningArapLine {
  direction: string
  partnerId?: string | null
  partnerCode?: string | null
  partnerName?: string | null
  docNo?: string
  amount?: number | null
  settledAmount?: number | null
  bizDate?: string | null
  dueDate?: string | null
  status?: string
  remark?: string | null
}

export interface OpeningArapView {
  exists?: boolean
  period?: string | null
  openingDate?: string | null
  receivableTotal?: number
  payableTotal?: number
  glReceivable?: number
  glPayable?: number
  arDifference?: number
  apDifference?: number
  settledCount?: number
  lines?: OpeningArapLine[]
}

export interface OpeningArapPayload {
  period: string
  lines: Array<{
    direction: string
    partnerId: string
    amount: number
    bizDate?: string
    dueDate?: string
    remark?: string
  }>
}

export function getOpeningArap() {
  return request.get('/v1/finance/opening/arap')
}

export function saveOpeningArap(data: OpeningArapPayload) {
  return request.post('/v1/finance/opening/arap', data)
}

// ---------------------------------------------------------------- M59-B 制造费用归集与分配

export interface OverheadItemView {
  lineNo?: number
  subjectCode: string
  subjectName?: string
  amount: number
  summary?: string
}

export interface OverheadPeriodView {
  period: string
  id?: string | null
  docNo?: string | null
  status?: string | null
  remark?: string | null
  totalAmount?: number
  voucherNo?: string | null
  voucherId?: string | null
  items?: OverheadItemView[]
  glBalance?: number
  glDiff?: number
  eligibleCount?: number
  excludedCount?: number
  excludedAmount?: number
  allocationId?: string | null
  allocationDocNo?: string | null
  allocationStatus?: string | null
  allocationTotal?: number
  canSave?: boolean
  canPost?: boolean
  canReverse?: boolean
  canAllocate?: boolean
  periodClosed?: boolean
}

export interface OverheadAllocationLineView {
  lineNo?: number
  transId?: string
  workOrderNo?: string
  materialId?: string
  materialName?: string
  quantity?: number
  baseValue?: number
  shareAmount?: number
  oldTargetAmount?: number
  newTargetAmount?: number
  adjustDocNo?: string | null
  status?: string
  zeroBase?: boolean
}

export interface OverheadAllocationView {
  id?: string | null
  docNo?: string | null
  period: string
  baseType?: string
  baseTotal?: number
  totalAmount?: number
  collectTotal?: number
  excludedCount?: number
  excludedAmount?: number
  glBalance?: number
  glDiff?: number
  voucherNo?: string | null
  status?: string | null
  createdTime?: string
  lines?: OverheadAllocationLineView[]
}

export function getOverheadPeriod(period: string) {
  return request.get('/v1/finance/overhead/period', { params: { period } }) as unknown as Promise<OverheadPeriodView>
}

export function saveOverheadPeriod(data: { period: string; remark?: string; items: OverheadItemView[] }) {
  return request.post('/v1/finance/overhead/period', data) as unknown as Promise<OverheadPeriodView>
}

export function postOverheadPeriod(id: string | number) {
  return request.post(`/v1/finance/overhead/period/${id}/post`) as unknown as Promise<OverheadPeriodView>
}

export function reverseOverheadPeriod(id: string | number) {
  return request.post(`/v1/finance/overhead/period/${id}/reverse`) as unknown as Promise<OverheadPeriodView>
}

export function previewOverheadAllocation(data: { period: string; baseType: string }) {
  return request.post('/v1/finance/overhead/allocation/preview', data) as unknown as Promise<OverheadAllocationView>
}

export function applyOverheadAllocation(data: { period: string; baseType: string }) {
  return request.post('/v1/finance/overhead/allocation', data) as unknown as Promise<OverheadAllocationView>
}

export function reverseOverheadAllocation(id: string | number) {
  return request.post(`/v1/finance/overhead/allocation/${id}/reverse`) as unknown as Promise<OverheadAllocationView>
}

export function getLatestOverheadAllocation(period: string) {
  return request.get('/v1/finance/overhead/allocation', { params: { period } }) as unknown as Promise<OverheadAllocationView | null>
}

// ---------------------------------------------------------------- M73 存货跌价准备

export interface ImpairmentSkipped {
  materialId?: string
  materialCode?: string
  materialName?: string
  qty?: number
  costAmount?: number
  reason?: string
}

export interface ImpairmentOverview {
  period: string
  asOfDate?: string
  status?: string
  docId?: string | null
  docNo?: string | null
  voucherNo?: string | null
  totalCostAmount?: number
  totalNrvAmount?: number
  requiredProvision?: number
  previousProvision?: number
  deltaAmount?: number
  itemCount?: number
  skippedCount?: number
  costZeroWarning?: boolean
  skipped?: ImpairmentSkipped[]
}

export interface ImpairmentItem {
  id?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  unit?: string
  category?: string
  qty?: number
  unrestrictedQty?: number
  costAmount?: number
  costPrice?: number
  estimatedPrice?: number
  priceSource?: string
  sellingExpense?: number
  taxAmount?: number
  furtherCost?: number
  nrvPrice?: number
  nrvAmount?: number
  impairmentAmount?: number
}

export interface ImpairmentDoc {
  id?: string
  docNo?: string
  status?: string
  period?: string
  asOfDate?: string
  totalCostAmount?: number
  totalNrvAmount?: number
  requiredProvision?: number
  previousProvision?: number
  deltaAmount?: number
  itemCount?: number
  skippedCount?: number
  voucherId?: string | null
  voucherNo?: string | null
  postedBy?: number
  postedTime?: string
  remark?: string
  createdTime?: string
  items?: ImpairmentItem[]
}

export function impairmentOverview(period: string) {
  return request.get('/v1/finance/impairment/overview', { params: { period } }) as unknown as Promise<ImpairmentOverview>
}

export function generateImpairment(period: string) {
  return request.post('/v1/finance/impairment/generate', null, { params: { period } }) as unknown as Promise<ImpairmentDoc>
}

export function listImpairment(params: { pageNum?: number; pageSize?: number; period?: string; status?: string }) {
  return request.get('/v1/finance/impairment', { params }) as unknown as Promise<{
    records?: ImpairmentDoc[]
    total?: number
  }>
}

export function getImpairment(id: string | number) {
  return request.get(`/v1/finance/impairment/${id}`) as unknown as Promise<ImpairmentDoc>
}

export function updateImpairmentItem(id: string | number, itemId: string, data: {
  estimatedPrice?: number
  sellingExpense?: number
  taxAmount?: number
  furtherCost?: number
  remark?: string
}) {
  return request.put(`/v1/finance/impairment/${id}/item/${itemId}`, data) as unknown as Promise<ImpairmentDoc>
}

export function postImpairment(id: string | number) {
  return request.post(`/v1/finance/impairment/${id}/post`) as unknown as Promise<ImpairmentDoc>
}

export function closeImpairment(id: string | number, reason?: string) {
  return request.post(`/v1/finance/impairment/${id}/close`, null, { params: { reason } }) as unknown as Promise<ImpairmentDoc>
}

// ---------------- 科目明细账与总账（M74） ----------------

/** 凭证业务类型字典项（后端 VoucherBizType 唯一来源，D14） */
export interface VoucherBizTypeOption {
  code: string
  name: string
}

export function getVoucherBizTypes() {
  return request.get('/v1/finance/voucher-biz-types')
}

/** 科目下拉项（含停用科目：历史账要能查） */
export interface SubjectOption {
  code: string
  name: string
  category?: string
  status?: string
}

export function listSubjects() {
  return request.get('/v1/finance/subjects')
}

export interface LedgerQuery {
  subjectCode: string
  from?: string
  to?: string
  includeChildren?: boolean
}

/** 明细账一行 */
export interface LedgerRow {
  voucherDate?: string
  docNo?: string
  bizType?: string
  bizTypeName?: string
  bizNo?: string
  summary?: string
  subjectCode?: string
  subjectName?: string
  debitAmount?: number
  creditAmount?: number
  direction?: string
  balance?: number
}

/** 明细账视图：期初 + 逐笔 + 本期合计 + 本年累计 + 期末（+ 未来凭证提示） */
export interface LedgerView {
  subjectCode?: string
  subjectName?: string
  category?: string
  includeChildren?: boolean
  childCodes?: string[]
  openingBalance?: number
  openingDirection?: string
  rows: LedgerRow[]
  periodDebit?: number
  periodCredit?: number
  yearDebit?: number
  yearCredit?: number
  yearFrom?: string
  yearTo?: string
  closingBalance?: number
  closingDirection?: string
  futureCount?: number
  futureDebit?: number
  futureCredit?: number
  totalRows?: number
}

export function getLedger(params: LedgerQuery) {
  return request.get('/v1/finance/reports/ledger', { params }) as unknown as Promise<LedgerView>
}

/** 总账一行（一个自然月；无发生额的月份也要出，D8） */
export interface GeneralLedgerMonth {
  month?: string
  openingBalance?: number
  debit?: number
  credit?: number
  closingBalance?: number
  closingDirection?: string
  voucherCount?: number
  partial?: boolean
}

export interface GeneralLedgerView {
  subjectCode?: string
  subjectName?: string
  category?: string
  includeChildren?: boolean
  childCodes?: string[]
  asOf?: string
  from?: string
  to?: string
  months: GeneralLedgerMonth[]
  totalDebit?: number
  totalCredit?: number
  closingBalance?: number
  closingDirection?: string
  futureCount?: number
  futureDebit?: number
  futureCredit?: number
}

export function getGeneralLedger(params: LedgerQuery) {
  return request.get('/v1/finance/reports/general-ledger', { params }) as unknown as Promise<GeneralLedgerView>
}

/** 费用报销单（M77）：提交 → 审批 → 记账 → 付款 */
export interface ExpenseClaim {
  id?: string
  docNo?: string
  status?: string
  claimDate?: string
  claimantId?: string
  claimantName?: string
  deptName?: string
  expenseType?: string
  payMethod?: string
  cashSubjectCode?: string
  totalAmount?: number
  voucherId?: string
  voucherNo?: string
  payVoucherId?: string
  payVoucherNo?: string
  paidDate?: string
  /** M78 红冲留痕：费用红冲凭证 */
  reverseVoucherId?: string
  reverseVoucherNo?: string
  /** M78 红冲留痕：付款红冲凭证（只有「挂账且已付款」的单才有） */
  reversePayVoucherId?: string
  reversePayVoucherNo?: string
  reversedDate?: string
  reverseReason?: string
  remark?: string
  createdTime?: string
}

export interface ExpenseClaimItem {
  id?: string
  lineNo?: number
  subjectCode?: string
  subjectName?: string
  amount?: number
  summary?: string
}

export interface ExpenseClaimDetail {
  claim: ExpenseClaim
  items: ExpenseClaimItem[]
  payableAmount?: number
}

export interface ExpenseClaimItemRequest {
  subjectCode: string
  amount: number
  summary?: string
}

export interface ExpenseClaimSaveRequest {
  claimDate: string
  claimantId?: string
  claimantName: string
  deptName?: string
  expenseType: string
  payMethod: string
  cashSubjectCode?: string
  remark?: string
  items: ExpenseClaimItemRequest[]
}

export interface ExpenseClaimQuery {
  pageNum?: number
  pageSize?: number
  status?: string
  expenseType?: string
  keyword?: string
  from?: string
  to?: string
  onlySubmitted?: boolean
}

export function listExpenseClaims(params: ExpenseClaimQuery) {
  return request.get('/v1/finance/expense-claims', { params }) as unknown as Promise<any>
}

/** 下拉字典：6 开头启用费用科目 + 类别（带默认科目）+ 支付方式 */
export function getExpenseClaimOptions() {
  return request.get('/v1/finance/expense-claims/options') as unknown as Promise<ExpenseClaimOptions>
}

export interface ExpenseClaimOptions {
  subjects: { code: string; name: string; category?: string; status?: string }[]
  expenseTypes: { value: string; label: string; defaultSubjectCode?: string }[]
  payMethods: { value: string; label: string }[]
}

export function getExpenseClaim(id: string | number) {
  return request.get(`/v1/finance/expense-claims/${id}`) as unknown as Promise<ExpenseClaimDetail>
}

export function createExpenseClaim(data: ExpenseClaimSaveRequest) {
  return request.post('/v1/finance/expense-claims', data) as unknown as Promise<ExpenseClaim>
}

export function updateExpenseClaim(id: string | number, data: ExpenseClaimSaveRequest) {
  return request.put(`/v1/finance/expense-claims/${id}`, data) as unknown as Promise<ExpenseClaimDetail>
}

export function deleteExpenseClaim(id: string | number) {
  return request.delete(`/v1/finance/expense-claims/${id}`) as unknown as Promise<void>
}

export function submitExpenseClaim(id: string | number) {
  return request.post(`/v1/finance/expense-claims/${id}/submit`) as unknown as Promise<void>
}

export function approveExpenseClaim(id: string | number) {
  return request.post(`/v1/finance/expense-claims/${id}/approve`) as unknown as Promise<void>
}

export function rejectExpenseClaim(id: string | number, comment: string) {
  return request.post(`/v1/finance/expense-claims/${id}/reject`, { comment }) as unknown as Promise<void>
}

/** 红冲（M78）：另出反向凭证 + 单据置 REVERSED，原凭证与历史期间都不动 */
export function reverseExpenseClaim(id: string | number, reason: string) {
  return request.post(`/v1/finance/expense-claims/${id}/reverse`, { reason }) as unknown as Promise<ExpenseClaimDetail>
}

/** 付款（仅挂账单）：借 2241 / 贷 1001|1002 */
export function payExpenseClaim(id: string | number, data: { paidDate: string; cashSubjectCode: string; remark?: string }) {
  return request.post(`/v1/finance/expense-claims/${id}/pay`, data) as unknown as Promise<ExpenseClaimDetail>
}

// ---------------------------------------------------------------- M79 应收票据

export interface BillReceivable {
  id?: string
  docNo?: string
  customerId?: string
  customerName?: string
  /** BANK_ACCEPT 银行承兑 / COMMERCIAL_ACCEPT 商业承兑 */
  billType?: string
  billNo?: string
  drawer?: string
  acceptor?: string
  issueDate?: string
  dueDate?: string
  amount?: number
  /** RECEIVED / COLLECTED / DISCOUNTED / ENDORSED / DISHONORED */
  status?: string
  receivedDate?: string
  sourceReceivableId?: string
  sourceReceivableNo?: string
  settlementId?: string
  settleVoucherId?: string
  settleVoucherNo?: string
  actionDate?: string
  actionVoucherId?: string
  actionVoucherNo?: string
  discountRate?: number
  discountDays?: number
  discountInterest?: number
  netAmount?: number
  endorseSupplierId?: string
  endorsePayableId?: string
  endorsePayableNo?: string
  dishonorReason?: string
  dishonorReceivableId?: string
  dishonorReceivableNo?: string
  remark?: string
}

export interface BillReceivableQuery {
  pageNum?: number
  pageSize?: number
  status?: string
  keyword?: string
  customerId?: string
  dueFrom?: string
  dueTo?: string
  onlyOverdue?: boolean
}

export interface BillReceivableSaveRequest {
  customerId?: string
  customerName?: string
  billType?: string
  billNo?: string
  drawer?: string
  acceptor?: string
  issueDate?: string
  dueDate?: string
  amount?: number
  receivedDate?: string
  receivableId?: string
  remark?: string
}

/** 四个动作共用一个请求体，按动作取用字段 */
export interface BillActionRequest {
  actionDate?: string
  rate?: number
  supplierId?: string
  payableId?: string
  reason?: string
}

export function listBillReceivables(params: BillReceivableQuery) {
  return request.get('/v1/finance/bill-receivables', { params }) as unknown as Promise<any>
}

export function getBillReceivable(id: string | number) {
  return request.get(`/v1/finance/bill-receivables/${id}`) as unknown as Promise<BillReceivable>
}

/** 收票抽屉的「可核销应收」下拉（同客户、未结 > 0） */
export function listBillReceivableOptions(customerId?: string) {
  return request.get('/v1/finance/bill-receivables/receivable-options',
    { params: { customerId } }) as unknown as Promise<ArapRecord[]>
}

/** 背书弹窗的「可抵付应付」下拉（同供应商、未结 > 0） */
export function listBillPayableOptions(supplierId?: string) {
  return request.get('/v1/finance/bill-receivables/payable-options',
    { params: { supplierId } }) as unknown as Promise<ArapRecord[]>
}

export function createBillReceivable(data: BillReceivableSaveRequest) {
  return request.post('/v1/finance/bill-receivables', data) as unknown as Promise<BillReceivable>
}

export function collectBill(id: string | number, data: BillActionRequest) {
  return request.post(`/v1/finance/bill-receivables/${id}/collect`, data) as unknown as Promise<BillReceivable>
}

export function discountBill(id: string | number, data: BillActionRequest) {
  return request.post(`/v1/finance/bill-receivables/${id}/discount`, data) as unknown as Promise<BillReceivable>
}

export function endorseBill(id: string | number, data: BillActionRequest) {
  return request.post(`/v1/finance/bill-receivables/${id}/endorse`, data) as unknown as Promise<BillReceivable>
}

export function dishonorBill(id: string | number, data: BillActionRequest) {
  return request.post(`/v1/finance/bill-receivables/${id}/dishonor`, data) as unknown as Promise<BillReceivable>
}

// ---------------------------------------------------------------- M80 应付票据

export interface BillPayable {
  id?: string
  docNo?: string
  supplierId?: string
  supplierName?: string
  /** BANK_ACCEPT / COMMERCIAL_ACCEPT */
  billType?: string
  billNo?: string
  payee?: string
  acceptor?: string
  issueDate?: string
  dueDate?: string
  amount?: number
  /** ISSUED / PAID / DISHONORED */
  status?: string
  sourcePayableId?: string
  sourcePayableNo?: string
  settlementId?: string
  settleVoucherId?: string
  settleVoucherNo?: string
  payDate?: string
  payVoucherId?: string
  payVoucherNo?: string
  dishonorDate?: string
  dishonorReason?: string
  dishonorVoucherId?: string
  dishonorVoucherNo?: string
  dishonorPayableId?: string
  dishonorPayableNo?: string
  remark?: string
}

export interface BillPayableQuery {
  pageNum?: number
  pageSize?: number
  status?: string
  keyword?: string
  supplierId?: string
  dueFrom?: string
  dueTo?: string
  onlyOverdue?: boolean
}

export interface BillPayableSaveRequest {
  supplierId?: string
  supplierName?: string
  billType?: string
  billNo?: string
  payee?: string
  acceptor?: string
  issueDate?: string
  dueDate?: string
  amount?: number
  payableId?: string
  remark?: string
}

/** 两个动作共用一个请求体：付款取 actionDate，退票取 actionDate + reason */
export interface BillPayableActionRequest {
  actionDate?: string
  reason?: string
}

export function listBillPayables(params: BillPayableQuery) {
  return request.get('/v1/finance/bill-payables', { params }) as unknown as Promise<any>
}

export function getBillPayable(id: string | number) {
  return request.get(`/v1/finance/bill-payables/${id}`) as unknown as Promise<BillPayable>
}

/** 开票抽屉的「可核销应付」下拉（同供应商、未结 > 0） */
export function listBillPayableSourceOptions(supplierId?: string) {
  return request.get('/v1/finance/bill-payables/payable-options',
    { params: { supplierId } }) as unknown as Promise<ArapRecord[]>
}

export function createBillPayable(data: BillPayableSaveRequest) {
  return request.post('/v1/finance/bill-payables', data) as unknown as Promise<BillPayable>
}

export function payBill(id: string | number, data: BillPayableActionRequest) {
  return request.post(`/v1/finance/bill-payables/${id}/pay`, data) as unknown as Promise<BillPayable>
}

export function dishonorPayableBill(id: string | number, data: BillPayableActionRequest) {
  return request.post(`/v1/finance/bill-payables/${id}/dishonor`, data) as unknown as Promise<BillPayable>
}

// ---------------------------------------------------------------- M81 银行存款对账

export interface BankStatement {
  id?: string
  docNo?: string
  accountCode?: string
  accountName?: string
  period?: string
  beginBalance?: number
  endBalance?: number
  lineCount?: number
  inTotal?: number
  outTotal?: number
  status?: string
  confirmBy?: number
  confirmTime?: string
  reopenReason?: string
  reopenTime?: string
  reopenBy?: number
  balanceMismatch?: boolean
  remark?: string
}

export interface BankStatementLine {
  id?: string
  statementId?: string
  seq?: number
  tradeDate?: string
  summary?: string
  counterparty?: string
  refNo?: string
  inAmount?: number
  outAmount?: number
  balance?: number
  matchStatus?: string
  matchedVoucherId?: string
  matchedVoucherNo?: string
  matchedLineId?: string
  matchedType?: string
  matchedAt?: string
  ignoreReason?: string
}

/** 候选/未达分录（企业侧）：一行凭证现金分录 */
export interface BankVoucherLine {
  voucherId?: string
  voucherNo?: string
  voucherDate?: string
  bizType?: string
  bizNo?: string
  lineId?: string
  lineNo?: number
  summary?: string
  subjectCode?: string
  debitAmount?: number
  creditAmount?: number
}

export interface BankStatementDetail {
  statement: BankStatement
  lines: BankStatementLine[]
}

export interface BankStatementLineRequest {
  tradeDate?: string
  summary?: string
  counterparty?: string
  refNo?: string
  inAmount?: number
  outAmount?: number
  balance?: number
}

export interface BankStatementSaveRequest {
  accountCode?: string
  period?: string
  beginBalance?: number
  endBalance?: number
  remark?: string
  lines?: BankStatementLineRequest[]
}

/** 余额调节表：四类未达 + 调整后余额 + 差异 */
export interface BankReconciliationView {
  accountCode?: string
  accountName?: string
  statementNo?: string
  period?: string
  periodFrom?: string
  periodTo?: string
  bankEnd?: number
  bookBalance?: number
  openingDiff?: number
  bookReceiptNotBank?: number
  bookPaymentNotBank?: number
  bankReceiptNotBook?: number
  bankPaymentNotBook?: number
  adjustedBank?: number
  diff?: number
  balanced?: boolean
  balanceMismatch?: boolean
  bookUnmatched?: BankVoucherLine[]
  bankUnmatched?: BankStatementLine[]
}

export interface BankStatementQuery {
  pageNum?: number
  pageSize?: number
  accountCode?: string
  period?: string
  status?: string
  keyword?: string
}

export function listBankStatements(params: BankStatementQuery) {
  return request.get('/v1/finance/bank-recon/statements', { params }) as unknown as Promise<any>
}

export function getBankStatement(id: string | number) {
  return request.get(`/v1/finance/bank-recon/statements/${id}`) as unknown as Promise<BankStatementDetail>
}

/** 对账账户下拉：1002 前缀、资产类、启用的银行存款科目 */
export function listBankAccounts() {
  return request.get('/v1/finance/bank-recon/accounts') as unknown as Promise<any[]>
}

export function getBankReconciliation(params: { accountCode?: string; asOf?: string; statementId?: string }) {
  return request.get('/v1/finance/bank-recon/reconciliation', { params }) as unknown as Promise<BankReconciliationView>
}

export function createBankStatement(data: BankStatementSaveRequest) {
  return request.post('/v1/finance/bank-recon/statements', data) as unknown as Promise<BankStatementDetail>
}

export function updateBankStatement(id: string | number, data: BankStatementSaveRequest) {
  return request.put(`/v1/finance/bank-recon/statements/${id}`, data) as unknown as Promise<BankStatement>
}

export function deleteBankStatement(id: string | number) {
  return request.delete(`/v1/finance/bank-recon/statements/${id}`) as unknown as Promise<void>
}

export function addBankLine(id: string | number, data: BankStatementLineRequest) {
  return request.post(`/v1/finance/bank-recon/statements/${id}/lines`, data) as unknown as Promise<BankStatementDetail>
}

export function updateBankLine(id: string | number, lineId: string, data: BankStatementLineRequest) {
  return request.put(`/v1/finance/bank-recon/statements/${id}/lines/${lineId}`, data) as unknown as Promise<BankStatementDetail>
}

export function deleteBankLine(id: string | number, lineId: string) {
  return request.delete(`/v1/finance/bank-recon/statements/${id}/lines/${lineId}`) as unknown as Promise<BankStatementDetail>
}

/** 自动匹配：逐行独立事务，返回 匹配/未匹配/冲突/同额多条 计数 */
export function autoMatchBankLines(id: string | number, windowDays?: number) {
  return request.post(`/v1/finance/bank-recon/statements/${id}/auto-match`, null,
    { params: { windowDays } }) as unknown as Promise<any>
}

export function listBankCandidates(id: string | number, lineId: string, windowDays?: number) {
  return request.get(`/v1/finance/bank-recon/statements/${id}/lines/${lineId}/candidates`,
    { params: { windowDays } }) as unknown as Promise<BankVoucherLine[]>
}

export function matchBankLine(id: string | number, lineId: string, voucherLineId: string) {
  return request.post(`/v1/finance/bank-recon/statements/${id}/lines/${lineId}/match`,
    { voucherLineId }) as unknown as Promise<BankStatementLine>
}

export function unmatchBankLine(id: string | number, lineId: string) {
  return request.post(`/v1/finance/bank-recon/statements/${id}/lines/${lineId}/unmatch`,
    null) as unknown as Promise<BankStatementLine>
}

export function ignoreBankLine(id: string | number, lineId: string, reason: string) {
  return request.post(`/v1/finance/bank-recon/statements/${id}/lines/${lineId}/ignore`,
    { reason }) as unknown as Promise<BankStatementLine>
}

export function unignoreBankLine(id: string | number, lineId: string) {
  return request.post(`/v1/finance/bank-recon/statements/${id}/lines/${lineId}/unignore`,
    null) as unknown as Promise<BankStatementLine>
}

export function confirmBankStatement(id: string | number) {
  return request.post(`/v1/finance/bank-recon/statements/${id}/confirm`, null) as unknown as Promise<BankStatement>
}

export function reopenBankStatement(id: string | number, reason: string) {
  return request.post(`/v1/finance/bank-recon/statements/${id}/reopen`, null,
    { params: { reason } }) as unknown as Promise<BankStatement>
}

// ---------------- 银行对账看板（M82，全部只读） ----------------

export interface BankMatrixCell {
  period?: string
  /** OK / MISMATCH / DRAFT / MISSING / CURRENT */
  status?: string
  statementNo?: string
  lineCount?: number
  begin?: number
  end?: number
  inTotal?: number
  outTotal?: number
  /** 期末 − (期初 + 收入 − 支出) */
  selfDiff?: number
}

export interface BankMatrixRow {
  accountCode?: string
  accountName?: string
  cells?: BankMatrixCell[]
}

export interface BankReconMatrix {
  periods?: string[]
  rows?: BankMatrixRow[]
  truncated?: boolean
  generatedAt?: string
}

export interface BankBoardOldest {
  side?: string
  docNo?: string
  ageDays?: number
  amount?: number
}

export interface BankReconBoardSummary {
  accounts?: string[]
  currentPeriod?: string
  confirmedCurrent?: number
  totalAccounts?: number
  overdueCells?: number
  mismatchCells?: number
  openItemCount?: number
  bookOpenAmount?: number
  bankOpenAmount?: number
  oldest?: BankBoardOldest
  truncated?: boolean
}

export interface BankOpenItem {
  side?: string
  date?: string
  docNo?: string
  lineRef?: number
  summary?: string
  counterparty?: string
  direction?: string
  amount?: number
  ageDays?: number
  bucket?: string
  flags?: string[]
  pairWith?: string
  duplicateGroup?: string[]
  firstSeenPeriod?: string
  periodsOutstanding?: number
  lineId?: string
}

export interface BankReconOpenItems {
  accountCode?: string
  accountName?: string
  period?: string
  asOf?: string
  periodFrom?: string
  totals?: {
    bookReceiptNotBank?: number
    bookPaymentNotBank?: number
    bankReceiptNotBook?: number
    bankPaymentNotBook?: number
  }
  bookItems?: BankOpenItem[]
  bankItems?: BankOpenItem[]
  truncated?: boolean
}

/** 月结对账矩阵：行 = 银行科目，列 = 最近 N 个自然月（末列固定当月） */
export function getBankReconMatrix(params: { accountCode?: string; months?: number }) {
  return request.get('/v1/finance/bank-recon/board/matrix',
    { params }) as unknown as Promise<BankReconMatrix>
}

/** 指标卡：合计跟账户筛选走（页面内自证，不与总账对账） */
export function getBankReconBoardSummary(params: { accountCode?: string; months?: number }) {
  return request.get('/v1/finance/bank-recon/board/summary',
    { params }) as unknown as Promise<BankReconBoardSummary>
}

/** 某账户某已确认期间的未达账项明细 + 四类金额 */
export function getBankReconOpenItems(params: { accountCode: string; period?: string }) {
  return request.get('/v1/finance/bank-recon/board/open-items',
    { params }) as unknown as Promise<BankReconOpenItems>
}

// ------------------------------------------------------------------ M83 往来对账单

export interface ArapStatementPartner {
  id?: string
  code?: string
  name?: string
  contact?: string
  phone?: string
  email?: string
  address?: string
  creditDays?: number
}

export interface ArapStatementLine {
  seq?: number
  date?: string
  /** BIZ 单据发生 / ADJUST 金额冲减 / SETTLE 核销 / REVERSE 核销作废 */
  kind?: string
  bizType?: string
  bizTypeName?: string
  docNo?: string
  bizNo?: string
  dueDate?: string
  debit?: number
  credit?: number
  balance?: number
  remark?: string
  method?: string
}

export interface ArapStatementOpenItem {
  docNo?: string
  bizType?: string
  bizTypeName?: string
  bizNo?: string
  bizDate?: string
  dueDate?: string
  amount?: number
  settled?: number
  outstanding?: number
  overdueDays?: number
  bucket?: string
}

export interface ArapStatement {
  type?: string
  partner?: ArapStatementPartner | null
  from?: string
  to?: string
  generatedAt?: string
  beginBalance?: number
  /** 增加落在哪一侧：DEBIT（应收）/ CREDIT（应付） */
  increaseSide?: string
  periodIncrease?: number
  periodIncreaseBiz?: number
  periodIncreaseReverse?: number
  periodDecrease?: number
  periodDecreaseAdjust?: number
  periodDecreaseSettle?: number
  endBalance?: number
  /** 期末 − 时点重放的期末，正常恒 0；不为 0 要显红提示 */
  diff?: number
  lines?: ArapStatementLine[]
  openItems?: ArapStatementOpenItem[]
  openTotal?: number
  overdueAmount?: number
  overdueCount?: number
  oldestOverdueDays?: number
  maxBucket?: string
  truncated?: boolean
  /** 存在「remark 写了冲减但没有 adjust 流水」的历史单据（净额口径提示） */
  approximateAdjust?: boolean
}

/** 一份往来对账单：期初 → 本期四类事件 → 期末，附期末未结清单 */
export function getArapStatement(params: {
  type?: string
  partnerId: string
  from: string
  to: string
}) {
  return request.get('/v1/finance/arap-statement',
    { params }) as unknown as Promise<ArapStatement>
}

/** 往来单位远程搜索（≤50 条，关键字必填） */
export function searchArapPartners(params: { type?: string; keyword: string }) {
  return request.get('/v1/finance/arap-statement/partners',
    { params }) as unknown as Promise<ArapStatementPartner[]>
}

/** 生产成本口径订正（M86）：把 5001 的贷方余额重分类到 5002，一期一张、可反做 */
export interface ProductionSplitFixView {
  period: string
  balance5001: number
  fixAmount: number
  periodIssueAmount: number
  periodReceiptAmount: number
  periodReceiptSplitAmount: number
  splitAmountRatio: number
  voucherId?: string
  voucherNo?: string
  voucherDate?: string
  alreadyFixed: boolean
}

export function fixProductionReceiptSplit(period: string) {
  return request.post('/v1/finance/production/receipt-split-fix',
    { period }) as unknown as Promise<ProductionSplitFixView>
}

export function rollbackProductionReceiptSplit(period: string) {
  return request.post('/v1/finance/production/receipt-split-fix/rollback',
    { period }) as unknown as Promise<ProductionSplitFixView>
}

/** 5002 差异结转（M87）：按各批当前成本把 5002 余额摊回完工入库流水，逐批重估，可反做 */
export interface CostVarianceCloseLineView {
  lineNo: number
  transId: string
  workOrderNo?: string
  materialId?: string
  materialName?: string
  quantity: number
  baseValue: number
  shareAmount: number
  oldTargetAmount: number
  newTargetAmount: number
  realizedQty: number
  stockAmount: number
  realizedAmount: number
  adjustDocNo?: string
  status?: string
}

/**
 * 5002 余额里的一段「账面与理想口径的差」（M127 建，M128 按可修性分级）。
 *
 * `severity` 决定它拦不拦结转：`FIXABLE` 是凭证与流水不一致的账错，必须先修；
 * `ABSORBED` 是工费两种估算不可比（修不了，结转时一并摊掉）。
 */
export interface CostVarianceBalanceItemView {
  code: 'REVALUATION_VOUCHER_GAP' | 'SPLIT_ESTIMATE_DIFF'
  label: string
  amount: number
  sign: 'PLUS' | 'MINUS'
  severity: 'FIXABLE' | 'ABSORBED'
  hint: string
}

/** 5002 余额分解：ideal + Σitems + unexplained == balance（M127），M128 起 clean 只看 blockingAmount */
export interface CostVarianceBalanceBreakdownView {
  balance: number
  idealBalance: number
  contaminatedAmount: number
  unexplainedAmount: number
  /** M128：需要先修的账错合计（|FIXABLE| + |残差|）——闸门的唯一判据 */
  blockingAmount: number
  /** M128：口径差合计，结转会一并摊掉 */
  absorbedAmount: number
  clean: boolean
  items: CostVarianceBalanceItemView[]
}

export interface CostVarianceCloseView {
  period: string
  balance: number
  totalAmount: number
  stockAmount: number
  realizedAmount: number
  candidateCount: number
  candidateCost: number
  maxClosable: number
  status?: string
  docNo?: string
  voucherDate?: string
  adjustDocNos?: string[]
  lines?: CostVarianceCloseLineView[]
  alreadyClosed: boolean
  periodClosed: boolean
  /** M127：余额分解；余额含非差异时 close 会被拒，需勾选强制 */
  balanceBreakdown?: CostVarianceBalanceBreakdownView
  forced?: boolean
  forceReason?: string
}

/** 结转预演：只算不落库，返回分摊到各批的明细 */
export function previewProductionVarianceClose(period: string) {
  return request.post('/v1/finance/production/variance-close/preview',
    { period }) as unknown as Promise<CostVarianceCloseView>
}

/** 结转：余额含非差异时后端会拒绝（30002），force=true 才放行并留痕 */
export function closeProductionVariance(period: string, force = false, forceReason?: string) {
  return request.post('/v1/finance/production/variance-close',
    { period, force, forceReason }) as unknown as Promise<CostVarianceCloseView>
}

export function rollbackProductionVariance(period: string) {
  return request.post('/v1/finance/production/variance-close/rollback',
    { period }) as unknown as Promise<CostVarianceCloseView>
}

export function getProductionVarianceClose(period: string) {
  return request.get('/v1/finance/production/variance-close',
    { params: { period } }) as unknown as Promise<CostVarianceCloseView>
}

/**
 * 成本重估两侧对照（M129）：单应记 / 流水已落 / 凭证 5002 净额 + 三类缺口清单。
 *
 * 回答「闸门报 835.34 的缺口到底在哪几张单上」。凭证是对的（真机 327 张逐张相等），
 * 缺的是流水这一侧的载体——所以修法是补流水与补凭证，不是改凭证。
 */
export interface RevaluationGapBucket {
  code: string
  label: string
  docCount: number
  amount: number
  docNos: string[]
  truncated: boolean
}

export interface RevaluationGapRow {
  docNo: string
  workOrderNo?: string
  bizDate?: string
  inStockAmount: number
  realizedAmount: number
  expectedAmount: number
  /** 该单凭证 5002 净贷；无凭证为 null */
  voucherNetCr?: number | null
  /** 一张单可能同时缺两样（真机 CA20261218-006：漏流水 + 对方科目记成 5001） */
  gapTypes: string[]
  gapAmount: number
}

export interface RevaluationReconcileView {
  period: string
  from: string
  to: string
  docCount: number
  inStockAmount: number
  realizedAmount: number
  expectedAmount: number
  flowAmount: number
  voucherAmount: number
  missingRealizedFlows: RevaluationGapBucket
  missingVouchers: RevaluationGapBucket
  wrongCounterSubject: RevaluationGapBucket
  /** 流水侧残差 = 应记 − 流水 − 漏记流水，应为 0 */
  flowResidual: number
  /** 凭证侧残差 = 应记 − 凭证 − 缺凭证 − 对方科目差，应为 0 */
  voucherResidual: number
  identityHolds: boolean
  repairable: boolean
  message: string
  rows: RevaluationGapRow[]
}

export interface RevaluationRepairItem {
  docNo: string
  action: 'FLOW_REALIZED' | 'VOUCHER' | 'COUNTER_SUBJECT_FIX'
  result: 'CREATED' | 'SKIPPED_EXISTS' | 'SKIPPED_ZERO' | 'FAILED'
  amount: number
  voucherDocNo?: string
  reason?: string
}

export interface RevaluationRepairResult {
  period: string
  repaired: number
  skipped: number
  skippedZeroAmount: number
  failed: number
  repairedAmount: number
  message: string
  items: RevaluationRepairItem[]
}

export function getRevaluationReconcile(period: string) {
  return request.get('/v1/finance/production/revaluation/reconcile',
    { params: { period } }) as unknown as Promise<RevaluationReconcileView>
}

/** 动作一：补「部分出库」单的已实现差额流水（幂等，可重复执行） */
export function repairRevaluationFlows(period: string) {
  return request.post('/v1/finance/production/revaluation/repair-flows',
    { period }) as unknown as Promise<RevaluationRepairResult>
}

/** 动作二：补缺凭证 + 补「对方科目订正」凭证（原凭证保留不动） */
export function repairRevaluationVouchers(period: string) {
  return request.post('/v1/finance/production/revaluation/repair-vouchers',
    { period }) as unknown as Promise<RevaluationRepairResult>
}

// ------------------------------------------------------------ 付款批（M101）

/** 付款排程候选行：一张未结应付 */
export interface PaymentCandidateRow {
  /** 雪花 id 一律 string（M95–M100 契约，M68 门禁 R1–R4 会拦） */
  payableId: string
  docNo?: string
  bizType?: string
  bizNo?: string
  dueDate?: string
  overdueDays?: number
  amount?: number
  settledAmount?: number
  unsettledAmount?: number
  suggestedAmount?: number
}

export interface PaymentCandidateGroup {
  supplierId: string
  supplierName?: string
  /** 未冲抵预付余额，仅参考（付款批不做自动抵扣） */
  prepayBalance?: number
  totalUnsettled?: number
  rows: PaymentCandidateRow[]
}

export interface PaymentRunCandidates {
  groups: PaymentCandidateGroup[]
  totalUnsettled?: number
  dueCount?: number
  overdueCount?: number
  asOf?: string
}

export interface PaymentRunItem {
  id?: string
  runId?: string
  payableId?: string
  payableDocNo?: string
  dueDate?: string
  unsettledAmount?: number
  amount?: number
}

export interface FinPaymentRun {
  id?: string
  docNo?: string
  supplierId?: string
  supplierName?: string
  method?: string
  payDate?: string
  totalAmount?: number
  itemCount?: number
  status?: string
  voucherId?: string
  voucherNo?: string
  remark?: string
  items?: PaymentRunItem[]
}

/** 到期应付排程：按供应商分组，组内按到期日升序 */
export function listPaymentRunCandidates(params: {
  dueFrom?: string
  dueTo?: string
  includeOverdue?: boolean
  supplierId?: string
}) {
  return request.get('/v1/finance/payment-run/candidates',
    { params }) as unknown as Promise<PaymentRunCandidates>
}

export function listPaymentRuns(params: {
  pageNum: number
  pageSize: number
  keyword?: string
  status?: string
  supplierId?: string
}) {
  return request.get('/v1/finance/payment-run',
    { params }) as unknown as Promise<{ records: FinPaymentRun[]; total: number }>
}

export function getPaymentRun(id: string) {
  return request.get(`/v1/finance/payment-run/${id}`) as unknown as Promise<FinPaymentRun>
}

export function createPaymentRun(payload: {
  supplierId: string
  method: string
  payDate: string
  remark?: string
  items: { payableId: string; amount?: number }[]
}) {
  return request.post('/v1/finance/payment-run', payload) as unknown as Promise<FinPaymentRun>
}

export function postPaymentRun(id: string) {
  return request.post(`/v1/finance/payment-run/${id}/post`) as unknown as Promise<FinPaymentRun>
}

export function voidPaymentRun(id: string, reason?: string) {
  return request.post(`/v1/finance/payment-run/${id}/void`,
    { reason }) as unknown as Promise<FinPaymentRun>
}

export function deletePaymentRun(id: string) {
  return request.delete(`/v1/finance/payment-run/${id}`) as unknown as Promise<void>
}

export function listPaymentMethods() {
  return request.get('/v1/finance/payment-run/methods') as unknown as Promise<string[]>
}

// ------------------------------------------------------------ 收款批（M102）

/** 收款排程候选行：一张未结应收 */
export interface ReceiptCandidateRow {
  /** 雪花 id 一律 string（M95–M100 契约） */
  receivableId: string
  docNo?: string
  bizType?: string
  bizNo?: string
  dueDate?: string
  overdueDays?: number
  amount?: number
  settledAmount?: number
  unsettledAmount?: number
  suggestedAmount?: number
  // 催收概况（M85 读时派生值，只读）
  collectCount?: number
  lastCollectDate?: string
  promiseDate?: string
  promiseAmount?: number
  promiseStatus?: string
  promiseDays?: number
}

export interface ReceiptCandidateGroup {
  customerId: string
  customerName?: string
  totalUnsettled?: number
  rows: ReceiptCandidateRow[]
}

export interface ReceiptRunCandidates {
  groups: ReceiptCandidateGroup[]
  totalUnsettled?: number
  dueCount?: number
  overdueCount?: number
  asOf?: string
}

export interface ReceiptRunItem {
  id?: string
  runId?: string
  receivableId?: string
  receivableDocNo?: string
  dueDate?: string
  unsettledAmount?: number
  amount?: number
}

export interface FinReceiptRun {
  id?: string
  docNo?: string
  customerId?: string
  customerName?: string
  method?: string
  receiptDate?: string
  totalAmount?: number
  itemCount?: number
  status?: string
  voucherId?: string
  voucherNo?: string
  remark?: string
  items?: ReceiptRunItem[]
}

/** 到期应收排程：按客户分组，组内按到期日升序 */
export function listReceiptRunCandidates(params: {
  dueFrom?: string
  dueTo?: string
  includeOverdue?: boolean
  customerId?: string
}) {
  return request.get('/v1/finance/receipt-run/candidates',
    { params }) as unknown as Promise<ReceiptRunCandidates>
}

export function listReceiptRuns(params: {
  pageNum: number
  pageSize: number
  keyword?: string
  status?: string
  customerId?: string
}) {
  return request.get('/v1/finance/receipt-run',
    { params }) as unknown as Promise<{ records: FinReceiptRun[]; total: number }>
}

export function getReceiptRun(id: string) {
  return request.get(`/v1/finance/receipt-run/${id}`) as unknown as Promise<FinReceiptRun>
}

export function createReceiptRun(payload: {
  customerId: string
  method: string
  receiptDate: string
  remark?: string
  items: { receivableId: string; amount?: number }[]
}) {
  return request.post('/v1/finance/receipt-run', payload) as unknown as Promise<FinReceiptRun>
}

export function postReceiptRun(id: string) {
  return request.post(`/v1/finance/receipt-run/${id}/post`) as unknown as Promise<FinReceiptRun>
}

export function voidReceiptRun(id: string, reason?: string) {
  return request.post(`/v1/finance/receipt-run/${id}/void`,
    { reason }) as unknown as Promise<FinReceiptRun>
}

export function deleteReceiptRun(id: string) {
  return request.delete(`/v1/finance/receipt-run/${id}`) as unknown as Promise<void>
}

export function listReceiptMethods() {
  return request.get('/v1/finance/receipt-run/methods') as unknown as Promise<string[]>
}

// ---------------- 材料成本差异期末分摊（M105） ----------------

/** 分摊预览（只读）：三个取数 + 已消耗比 + 预计结转额 */
export interface PriceDiffAllocPreview {
  period?: string
  fromDate?: string
  toDate?: string
  /** 1404 截至期末余额（借正贷负） */
  diffBalance?: number
  openingStock?: number
  stockDebit?: number
  stockCredit?: number
  availableStock?: number
  allocRate?: number
  allocAmount?: number
  remainAmount?: number
  existingAllocId?: string | null
  existingDocNo?: string | null
  closed?: boolean
  note?: string
}

export interface PriceDiffAllocView {
  id?: string
  docNo?: string
  period?: string
  toDate?: string
  diffBalance?: number
  allocRate?: number
  allocAmount?: number
  voucherId?: string | null
  voucherNo?: string | null
  status?: string
  reversedVoucherNo?: string | null
  reversedDate?: string | null
  remark?: string | null
  createdTime?: string
}

export function previewPriceDiffAlloc(period: string) {
  return request.get('/v1/finance/price-diff-alloc/preview',
    { params: { period } }) as unknown as Promise<PriceDiffAllocPreview>
}

/** 执行分摊：一期最多一张有效单，重复调用返回 30002 */
export function allocatePriceDiffAlloc(period: string, remark?: string) {
  return request.post('/v1/finance/price-diff-alloc',
    { period, remark }) as unknown as Promise<PriceDiffAllocView>
}

/** 反做：红冲凭证落回原期间期末，原期间已关账会被拒（需先反关账） */
export function reversePriceDiffAlloc(id: string) {
  return request.post(`/v1/finance/price-diff-alloc/${id}/reverse`) as unknown as Promise<PriceDiffAllocView>
}

export function listPriceDiffAlloc(period?: string) {
  return request.get('/v1/finance/price-diff-alloc',
    { params: { period } }) as unknown as Promise<PriceDiffAllocView[]>
}

// ---------------- 应收坏账准备（M142，账龄法） ----------------

export interface BadDebtBucket {
  /** 0_30 / 31_60 / 61_90 / OVER_90 */
  bucketKey: string
  bucketLabel: string
  amount?: number
  /** 小数：0.01 = 1% */
  rate?: number
  provision?: number
}

export interface BadDebtRates {
  rate0To30?: number
  rate31To60?: number
  rate61To90?: number
  rateOver90?: number
}

export interface BadDebtPreview extends BadDebtRates {
  period?: string
  asOfDate?: string
  rows?: BadDebtBucket[]
  outstandingTotal?: number
  targetAmount?: number
  openingBalance?: number
  diffAmount?: number
  /** PROVISION 补提 / RELEASE 冲回 / NONE 不足 1 分不出凭证 */
  action?: string
  existingDoc?: boolean
  existingDocNo?: string
  periodClosed?: boolean
  generatable?: boolean
  blockers?: string[]
  notes?: string[]
}

export interface BadDebtDoc extends BadDebtRates {
  id?: string
  docNo?: string
  period?: string
  asOfDate?: string
  status?: string
  /** 列表接口返回的是落库实体，四档金额是四个字段（快照），详情接口另有 rows */
  bucket0To30?: number
  bucket31To60?: number
  bucket61To90?: number
  bucketOver90?: number
  rows?: BadDebtBucket[]
  outstandingTotal?: number
  targetAmount?: number
  openingBalance?: number
  diffAmount?: number
  action?: string
  voucherId?: string | null
  voucherNo?: string | null
  reversedVoucherId?: string | null
  reversedVoucherNo?: string | null
  reversedDate?: string | null
  remark?: string | null
  createdTime?: string
}

/** 只算不写：改比例先看四档金额与差额 */
export function previewBadDebt(params: { asOf?: string } & BadDebtRates) {
  return request.get('/v1/finance/bad-debts/preview', { params }) as unknown as Promise<BadDebtPreview>
}

/** 生成计提单：同期间已有有效单会被拒（30002） */
export function generateBadDebt(params: { asOf?: string; remark?: string } & BadDebtRates) {
  return request.post('/v1/finance/bad-debts', null, { params }) as unknown as Promise<BadDebtDoc>
}

/** 作废：红冲凭证落回原基准日所在期间期末，原期间已关账会被拒 */
export function reverseBadDebt(id: string, reason?: string) {
  return request.post(`/v1/finance/bad-debts/${id}/reverse`, null,
    { params: { reason } }) as unknown as Promise<BadDebtDoc>
}

export function listBadDebt(params: { pageNum?: number; pageSize?: number; period?: string; status?: string }) {
  return request.get('/v1/finance/bad-debts', { params }) as unknown as Promise<{
    records?: BadDebtDoc[]
    total?: number | string
  }>
}

export function getBadDebt(id: string | number) {
  return request.get(`/v1/finance/bad-debts/${id}`) as unknown as Promise<BadDebtDoc>
}

// ---------------- M143 资金计划（未来现金头寸预测）

export interface CashForecastBucket {
  bucketKey: string
  bucketLabel: string
  inflow?: number
  outflow?: number
  net?: number
  position?: number | null
  countIn?: number
  countOut?: number
  included?: boolean
  firstDueDate?: string | null
}

export interface CashForecastItem {
  type?: string
  docNo?: string
  partyName?: string
  dueDate?: string | null
  amount?: number
  bucketKey?: string
  direction?: string
  overdueDays?: number
}

export interface CashForecastAccount {
  code?: string
  name?: string
  balance?: number
}

export interface CashForecastGap {
  bucketKey?: string
  bucketLabel?: string
  shortfall?: number
  firstDueDate?: string | null
}

export interface CashForecast {
  asOf?: string
  days?: number
  openingCash?: number
  accounts?: CashForecastAccount[]
  buckets?: CashForecastBucket[]
  gaps?: CashForecastGap[]
  prepaidOpen?: number
  prepaidCount?: number
  items?: CashForecastItem[]
  truncated?: boolean
  inflowTotal?: number
  outflowTotal?: number
  netTotal?: number
  positionEnd?: number
  noDueInflow?: number
  noDueOutflow?: number
  noDueCount?: number
  notes?: string[]
}

/** 资金计划：只读。days 只影响明细展开范围，汇总永远是全量 */
export function forecastCash(params: { asOf?: string; includeOverdue?: boolean; days?: number }) {
  return request.get('/v1/finance/cash-forecast', { params }) as unknown as Promise<CashForecast>
}

export interface VatRateRow {
  direction?: string
  taxRate?: number
  lineCount?: number
  netAmount?: number
  taxAmount?: number
  amount?: number
}

export interface VatHistoryRow {
  direction?: string
  docType?: string
  lineCount?: number
  amount?: number
}

export interface VatFiling {
  period?: string
  periodStatus?: string
  outputTax?: number
  outputReverse?: number
  outputNet?: number
  inputTax?: number
  inputReverse?: number
  inputNet?: number
  openingCredit?: number
  payable?: number
  closingCredit?: number
  docDiffOutput?: number
  docDiffInput?: number
  docConsistent?: boolean
  rows?: VatRateRow[]
  historyRows?: VatHistoryRow[]
  historyAmount?: number
  historyCount?: number
}

/** 增值税申报底稿：主表读账载（2221-01/02），附表读单据行，两者差额并列 */
export function vatFiling(period?: string) {
  return request.get('/v1/finance/vat-filing', { params: { period } }) as unknown as Promise<VatFiling>
}

export interface SurchargePreview {
  period?: string
  asOfDate?: string
  outputNet?: number
  inputNet?: number
  openingCredit?: number
  payable?: number
  baseAmount?: number
  cityRate?: number
  cityTax?: number
  eduRate?: number
  eduTax?: number
  localEduRate?: number
  localEduTax?: number
  totalAmount?: number
  skipped?: boolean
  reason?: string
  existingDocId?: number
  existingDocNo?: string
  periodClosed?: boolean
}

export interface SurchargeDoc {
  id?: number
  docNo?: string
  period?: string
  asOfDate?: string
  baseAmount?: number
  cityRate?: number
  cityTax?: number
  eduRate?: number
  eduTax?: number
  localEduRate?: number
  localEduTax?: number
  totalAmount?: number
  voucherId?: number
  voucherNo?: string
  status?: string
  reversedVoucherId?: number
  reversedDate?: string
  remark?: string
  skipped?: boolean
  reason?: string
}

export interface SurchargeRow {
  id?: number
  docNo?: string
  period?: string
  asOfDate?: string
  baseAmount?: number
  cityRate?: number
  cityTax?: number
  eduRate?: number
  eduTax?: number
  localEduRate?: number
  localEduTax?: number
  totalAmount?: number
  voucherId?: number
  status?: string
  reversedVoucherId?: number
  reversedDate?: string
  remark?: string
}

/** 附加税费计提预览：基数读 M147 应纳额正数部分，税率可调 */
export function surchargePreview(params: { period?: string; cityRate?: number }) {
  return request.get('/v1/finance/surcharge-provision/preview', { params }) as unknown as Promise<SurchargePreview>
}

/** 计提：建单 + 凭证（留抵月份返回 skipped，不建单） */
export function surchargeGenerate(params: { period?: string; cityRate?: number; remark?: string }) {
  return request.post('/v1/finance/surcharge-provision', null, { params }) as unknown as Promise<SurchargeDoc>
}

/** 作废：红冲凭证落原期间 */
export function surchargeReverse(id: number, reason?: string) {
  return request.post(`/v1/finance/surcharge-provision/${id}/reverse`, null, { params: { reason } }) as unknown as Promise<SurchargeDoc>
}

/** 台账 */
export function surchargeList(params: { period?: string; status?: string; pageNum?: number; pageSize?: number }) {
  return request.get('/v1/finance/surcharge-provision', { params }) as unknown as Promise<{
    records: SurchargeRow[]; total: number
  }>
}

// ---------------------------------------------------------------- M149 税款缴纳

export interface VatTransferPreview {
  id?: number
  docNo?: string
  period?: string
  asOfDate?: string
  outputNet?: number
  inputNet?: number
  payable?: number
  creditAmount?: number
  voucherId?: number
  voucherNo?: string
  status?: string
  reversedVoucherId?: number
  reversedVoucherNo?: string
  reversedDate?: string
  remark?: string
  /** 同期已有有效结转单（有值即不能重复结转） */
  existingDocId?: number
  existingDocNo?: string
  periodClosed?: boolean
  skipped?: boolean
  reason?: string
}

export interface VatTransferRow {
  id?: number
  docNo?: string
  period?: string
  asOfDate?: string
  outputNet?: number
  inputNet?: number
  payable?: number
  creditAmount?: number
  voucherId?: number
  status?: string
  reversedVoucherId?: number
  reversedDate?: string
  remark?: string
}

export type VatTransferDoc = VatTransferPreview

export interface TaxPaymentPreview {
  period?: string
  vatBalance?: number
  cityBalance?: number
  eduBalance?: number
  localEduBalance?: number
  /** 应交企业所得税（2221-07）余额，M150 加 */
  incomeTaxBalance?: number
  availableTotal?: number
  paidVat?: number
  paidCity?: number
  paidEdu?: number
  paidLocalEdu?: number
  paidIncomeTax?: number
  paidTotal?: number
  transferred?: boolean
  transferDocNo?: string
  payableFromFiling?: number
  periodClosed?: boolean
}

export interface TaxPaymentDoc {
  id?: number
  docNo?: string
  period?: string
  payDate?: string
  payMethod?: string
  vatAmount?: number
  cityTax?: number
  eduTax?: number
  localEduTax?: number
  /** 企业所得税部分（冲 2221-07），M150 加 */
  incomeTaxAmount?: number
  totalAmount?: number
  voucherId?: number
  voucherNo?: string
  status?: string
  reversedVoucherId?: number
  reversedVoucherNo?: string
  reversedDate?: string
  remark?: string
  skipped?: boolean
  reason?: string
}

export type TaxPaymentRow = TaxPaymentDoc

export interface SurchargeRate {
  cityRate?: number
  eduRate?: number
  localEduRate?: number
  configured?: boolean
}

/** 增值税月末结转预览：底稿三数 + 要记入 2221-06 的额度 */
export function vatTransferPreview(period?: string) {
  return request.get('/v1/finance/tax-payment/transfer/preview', { params: { period } }) as unknown as Promise<VatTransferPreview>
}

/** 月末结转：建单 + 凭证（销项进项都为 0 时返回 skipped） */
export function vatTransfer(params: { period?: string; remark?: string }) {
  return request.post('/v1/finance/tax-payment/transfer', null, { params }) as unknown as Promise<VatTransferDoc>
}

/** 反结转：2221-06 已被缴纳时会拒绝，要求先作废缴款单 */
export function vatTransferReverse(id: number, reason?: string) {
  return request.post(`/v1/finance/tax-payment/transfer/${id}/reverse`, null, { params: { reason } }) as unknown as Promise<VatTransferDoc>
}

export function vatTransferList(params: { period?: string; status?: string; pageNum?: number; pageSize?: number }) {
  return request.get('/v1/finance/tax-payment/transfer', { params }) as unknown as Promise<{
    records: VatTransferRow[]; total: number
  }>
}

/** 缴纳预览：四个应交科目的贷方余额 + 本期已缴 */
export function taxPaymentPreview(period?: string) {
  return request.get('/v1/finance/tax-payment/preview', { params: { period } }) as unknown as Promise<TaxPaymentPreview>
}

/** 缴纳：一条凭证（借 2221-06/03/04/05 / 贷 1001|1002），金额不得超各科目余额 */
export function taxPaymentPay(body: {
  period?: string
  payDate?: string
  payMethod?: string
  vatAmount?: number
  cityTax?: number
  eduTax?: number
  localEduTax?: number
  /** 企业所得税（冲 2221-07），M150 起第五项 */
  incomeTax?: number
  remark?: string
}) {
  return request.post('/v1/finance/tax-payment/pay', body) as unknown as Promise<TaxPaymentDoc>
}

export function taxPaymentReverse(id: number, reason?: string) {
  return request.post(`/v1/finance/tax-payment/${id}/reverse`, null, { params: { reason } }) as unknown as Promise<TaxPaymentDoc>
}

export function taxPaymentList(params: { period?: string; status?: string; pageNum?: number; pageSize?: number }) {
  return request.get('/v1/finance/tax-payment', { params }) as unknown as Promise<{
    records: TaxPaymentRow[]; total: number
  }>
}

/** 附加税费率配置（单行/租户，只影响计提的默认值） */
export function surchargeRateGet() {
  return request.get('/v1/finance/tax-payment/rate') as unknown as Promise<SurchargeRate>
}

export function surchargeRateSave(body: { cityRate?: number; eduRate?: number; localEduRate?: number }) {
  return request.put('/v1/finance/tax-payment/rate', body) as unknown as Promise<SurchargeRate>
}

// ---------------------------------------------------------------- M150 企业所得税季度预缴

export interface IncomeTaxPreview {
  period?: string
  quarter?: string
  asOfDate?: string
  /** 本年累计利润总额（取利润表「三、利润总额」） */
  yearProfit?: number
  /** 税基 = max(0, 利润)，亏损为 0 */
  taxableProfit?: number
  taxRate?: number
  /** 年累计应纳税额 */
  taxAmount?: number
  /** 本年已预缴累计 */
  provisionedBefore?: number
  /** 本次应预缴 = taxAmount − provisionedBefore */
  currentAmount?: number
  /** 2221-07 当前贷方余额 */
  payableBalance?: number
  existingDocId?: number
  existingDocNo?: string
  periodClosed?: boolean
  skipped?: boolean
  reason?: string
}

export interface IncomeTaxDoc {
  id?: number
  docNo?: string
  period?: string
  quarter?: string
  asOfDate?: string
  yearProfit?: number
  taxRate?: number
  taxAmount?: number
  provisionedBefore?: number
  currentAmount?: number
  voucherId?: number
  voucherNo?: string
  status?: string
  reversedVoucherId?: number
  reversedVoucherNo?: string
  reversedDate?: string
  remark?: string
}

export type IncomeTaxRow = IncomeTaxDoc

/** 预缴预览：本年累计利润总额 → 应纳税额 → 减本年已预缴 = 本次应预缴（只算不写） */
export function incomeTaxPreview(params: { period?: string; taxRate?: number }) {
  return request.get('/v1/finance/income-tax/preview', { params }) as unknown as Promise<IncomeTaxPreview>
}

/** 计提：一条凭证（借 6801 / 贷 2221-07）；亏损或已缴足返回 skipped，不落库不出凭证 */
export function incomeTaxGenerate(body: { period?: string; taxRate?: number; remark?: string }) {
  return request.post('/v1/finance/income-tax', body) as unknown as Promise<IncomeTaxDoc>
}

export function incomeTaxReverse(id: number, reason?: string) {
  return request.post(`/v1/finance/income-tax/${id}/reverse`, null, { params: { reason } }) as unknown as Promise<IncomeTaxDoc>
}

export function incomeTaxList(params: { period?: string; status?: string; pageNum?: number; pageSize?: number }) {
  return request.get('/v1/finance/income-tax', { params }) as unknown as Promise<{
    records: IncomeTaxRow[]; total: number
  }>
}
