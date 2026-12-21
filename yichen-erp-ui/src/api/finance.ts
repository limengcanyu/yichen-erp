import request from './request'

export interface FinVoucher {
  id?: number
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
  id?: number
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

export function getVoucher(id: number) {
  return request.get(`/v1/finance/vouchers/${id}`)
}

export function voidVoucher(id: number) {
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
  id?: number
  docNo?: string
  customerId?: number
  supplierId?: number
  bizNo?: string
  amount?: number
  settledAmount?: number
  invoicedAmount?: number
  dueDate?: string
  status?: string
  remark?: string
}

export interface Settlement {
  id?: number
  docNo?: string
  settleType?: string
  targetId?: number
  amount?: number
  settleDate?: string
  method?: string
  remark?: string
  /** 对应凭证号（未记账为 null） */
  voucherDocNo?: string
  /** 凭证状态 POSTED / VOID（未记账为 null） */
  voucherStatus?: string
}

export interface BackfillResult {
  total?: number
  posted?: number
  existed?: number
  skippedPeriodClosed?: number
  failed?: number
  messages?: string[]
}

export interface ProfitReport {
  revenue?: number
  cost?: number
  grossProfit?: number
  margin?: number
  /** 本年利润（4103 截至期末的贷方净额，M33 结转损益产生） */
  yearProfit?: number
}

export function listReceivables(params: {
  pageNum: number; pageSize: number; customerId?: number; status?: string; keyword?: string
}) {
  return request.get('/v1/finance/receivables', { params })
}

export function listPayables(params: {
  pageNum: number; pageSize: number; supplierId?: number; status?: string; keyword?: string
}) {
  return request.get('/v1/finance/payables', { params })
}

export function settleReceivable(id: number, data: {
  amount: number; settleDate?: string; method?: string; remark?: string
}) {
  return request.post(`/v1/finance/receivables/${id}/settle`, data)
}

export function settlePayable(id: number, data: {
  amount: number; settleDate?: string; method?: string; remark?: string
}) {
  return request.post(`/v1/finance/payables/${id}/settle`, data)
}

/** 历史核销补账：幂等，已关账期间会跳过并计数 */
export function backfillSettlements() {
  return request.post('/v1/finance/settlements/backfill')
}

export function listSettlements(params: { settleType: string; targetId: number }) {
  return request.get('/v1/finance/settlements', { params })
}

export function profitReport(params: { from?: string; to?: string }) {
  return request.get('/v1/finance/reports/profit', { params })
}

// ---------------- 资产负债表（M35-A） ----------------

export interface BalanceSheetRow {
  section?: 'ASSET' | 'LIABILITY' | 'EQUITY'
  level?: number
  name?: string
  /** 明细行由哪些科目组成，如 "1001,1002" */
  codes?: string
  endAmount?: number
  beginAmount?: number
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
  id?: number
  invoiceId?: number
  lineNo?: number
  receiveItemId?: number
  orderItemId?: number
  materialId?: number
  quantity?: number
  price?: number
  amount?: number
}

/** 可开票的入库行（GET /v1/finance/invoices/receive-lines） */
export interface ReceiveLine {
  receiveItemId: number
  orderItemId?: number
  materialId: number
  quantity: number
  price: number
  invoicedQty: number
}

export interface InvoiceRecord {
  id?: number
  docNo?: string
  invoiceType?: 'OUTPUT' | 'INPUT'
  targetId?: number
  sourceNo?: string
  partnerId?: number
  invoiceNo?: string
  invoiceTitle?: string
  taxNo?: string
  invoiceDate?: string
  amount?: number
  status?: 'DRAFT' | 'ISSUED' | 'VOID'
  issuedTime?: string
  voidTime?: string
  /** 进项发票：来源采购订单号（后端两跳回填） */
  purchaseOrderNo?: string
  /** 明细行（详情接口返回） */
  items?: InvoiceItem[]
  remark?: string
}

export function listInvoices(params: {
  pageNum: number; pageSize: number; invoiceType?: string; status?: string; keyword?: string; targetId?: number
  purchaseOrderNo?: string
}) {
  return request.get('/v1/finance/invoices', { params })
}

export function getInvoice(id: number) {
  return request.get(`/v1/finance/invoices/${id}`)
}

export function createInvoice(data: {
  invoiceType: 'OUTPUT' | 'INPUT'; targetId: number; amount?: number; remark?: string
  items?: { receiveItemId: number; quantity: number; price?: number }[]
}) {
  return request.post('/v1/finance/invoices', data)
}

/** 按入库行开票的候选行（进项，M12-K-B） */
export function listInvoiceReceiveLines(payableId: number) {
  return request.get('/v1/finance/invoices/receive-lines', { params: { payableId } })
}

export function issueInvoice(id: number, data: {
  invoiceNo: string; invoiceTitle?: string; taxNo?: string; invoiceDate?: string
}) {
  return request.post(`/v1/finance/invoices/${id}/issue`, data)
}

export function voidInvoice(id: number) {
  return request.post(`/v1/finance/invoices/${id}/void`)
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
  canReopen?: boolean
  remark?: string
}

export function listPeriods() {
  return request.get('/v1/finance/periods')
}

export function closePeriod(period: string, remark?: string) {
  return request.post(`/v1/finance/periods/${period}/close`, { remark })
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
}

export function cashFlow(params: { from: string; to?: string }): Promise<CashFlowView> {
  return request.get('/v1/finance/reports/cash-flow', { params }) as unknown as Promise<CashFlowView>
}
