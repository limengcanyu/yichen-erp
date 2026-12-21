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
  debitTotal?: number
  creditTotal?: number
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

export function listSettlements(params: { settleType: string; targetId: number }) {
  return request.get('/v1/finance/settlements', { params })
}

export function profitReport(params: { from?: string; to?: string }) {
  return request.get('/v1/finance/reports/profit', { params })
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
