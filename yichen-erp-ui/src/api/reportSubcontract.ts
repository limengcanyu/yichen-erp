import request from './request'

/** 委外台账的一行：一张委外单（M61） */
export interface SubcontractLedgerRow {
  id?: number
  docNo?: string
  supplierId?: number
  /** 供应商名（服务层回填，查不到时为 ID:xxx） */
  supplierName?: string
  subcontractDate?: string
  status?: string
  orderedQty?: number
  receivedQty?: number
  pendingQty?: number
  totalProcessingAmount?: number
  issuedAmount?: number
  receivedComponentAmount?: number
  /** 应计加工费（只算加工费，不含料钱）——原名 paidProcessingAmount，语义其实是应计，M62 改名 */
  accruedProcessingAmount?: number
  returnedAmount?: number
  /** 在供应商处的料（1408 上还占着的钱） */
  outsideAmount?: number
  /** 损耗待处理金额 */
  lossAmount?: number
  lastMoveDate?: string
  daysOutside?: number
  lossPending?: boolean
  closedWithOutside?: boolean
}

/** 台账合计：跟筛选、不含分页 */
export interface SubcontractLedgerSummary {
  docCount?: number
  orderedQty?: number
  receivedQty?: number
  processingTotal?: number
  issuedAmount?: number
  receivedComponentAmount?: number
  returnedAmount?: number
  outsideAmount?: number
  lossAmount?: number
  closedWithOutsideCount?: number
}

export interface SubcontractLedgerResponse {
  records?: SubcontractLedgerRow[]
  total?: number
  summary?: SubcontractLedgerSummary
}

/** 在外物资：一行一个供应商 */
export interface SubcontractOutsideRow {
  supplierId?: number
  supplierName?: string
  outsideAmount?: number
  docCount?: number
  earliestDate?: string
  earliestMoveDate?: string
  lastMoveDate?: string
  maxDaysOutside?: number
  bucket0to30?: number
  bucket31to60?: number
  bucket61to90?: number
  bucketOver90?: number
}

/**
 * 在外物资 + 1408 对账。
 * filteredOutside 跟筛选；totalOutside 全量——**对账只看 totalOutside**。
 */
export interface SubcontractOutsideResponse {
  rows?: SubcontractOutsideRow[]
  filteredOutside?: number
  totalOutside?: number
  glBalance?: number
  variance?: number
  balanced?: boolean
  reasons?: string[]
  docCount?: number
  anySubcontract?: boolean
}

/** 在外明细：某供应商下还有在外料的单 */
export interface SubcontractOutsideLine {
  subcontractId?: number
  docNo?: string
  subcontractDate?: string
  status?: string
  issuedAmount?: number
  receivedComponentAmount?: number
  returnedAmount?: number
  outsideAmount?: number
  lastMoveDate?: string
  daysOutside?: number
  closedWithOutside?: boolean
}

export interface SubcontractLedgerQuery {
  pageNum?: number
  pageSize?: number
  keyword?: string
  supplierId?: number
  status?: string
  from?: string
  to?: string
  onlyOpen?: boolean
  hasOutside?: boolean
}

export const subcontractLedgerReport = (params: SubcontractLedgerQuery): Promise<SubcontractLedgerResponse> =>
  request.get('/v1/reports/subcontract/ledger', { params })

export const subcontractOutsideReport = (params: { asOf?: string; supplierId?: number }):
  Promise<SubcontractOutsideResponse> =>
  request.get('/v1/reports/subcontract/outside', { params })

/** 下钻：某供应商还有在外料的单（最多 200 行） */
export const subcontractOutsideLines = (params: { supplierId: number; asOf?: string }):
  Promise<SubcontractOutsideLine[]> =>
  request.get('/v1/reports/subcontract/outside/lines', { params })

// ---------------------------------------------------------------- 加工费结算（M62）

/** 结算明细：一行一张委外收货单 */
export interface SubcontractSettlementLine {
  receiptId?: number
  receiptNo?: string
  receiptDate?: string
  subcontractId?: number
  subcontractNo?: string
  supplierId?: number
  supplierName?: string
  /** 应计：收货单上的加工费 */
  processingAmount?: number
  settledAmount?: number
  /** 未付 = 应计 − 已付；负数=已付超过应计（账脏，体检会报） */
  unpaidAmount?: number
  /** 已开票（按发票表重放，M63；不含已付，四数互不包含） */
  invoicedAmount?: number
  /** 未开票 = 应计 − 已开票 */
  uninvoicedAmount?: number
  payableId?: number
  payableFoundId?: number
  payableNo?: string
  payableAmount?: number
  dueDate?: string
  /** 到期日是按「收货日 + 供应商账期」推算的（应付上没写 due_date） */
  estimatedDue?: boolean
  overdueDays?: number | null
  missingPayable?: boolean
  amountMismatch?: boolean
  /** 应付 invoiced_amount（当前值） */
  payableInvoicedAmount?: number
  /** 这一单的应付已开票额与发票净额不等 */
  invoicedMismatch?: boolean
}

/** 结算汇总：一行一个供应商 */
export interface SubcontractSettlementRow {
  supplierId?: number
  supplierName?: string
  docCount?: number
  accruedAmount?: number
  /** 已开票（M63） */
  invoicedAmount?: number
  /** 未开票 */
  uninvoicedAmount?: number
  settledAmount?: number
  unpaidAmount?: number
  overdueAmount?: number
  maxOverdueDays?: number
  earliestDueDate?: string
  problemCount?: number
}

export interface SubcontractSettlementTotals {
  supplierCount?: number
  docCount?: number
  accruedAmount?: number
  invoicedAmount?: number
  uninvoicedAmount?: number
  settledAmount?: number
  unpaidAmount?: number
  overdueAmount?: number
  overdueSupplierCount?: number
}

/** 体检四项：只报单笔异常，healthy=false 时页面给黄条 */
export interface SubcontractSettlementCheck {
  healthy?: boolean
  receiptWithoutPayableCount?: number
  receiptWithoutPayable?: string[]
  payableWithoutReceiptCount?: number
  payableWithoutReceipt?: string[]
  amountMismatchCount?: number
  amountMismatch?: string[]
  /** ④ 应付已开票额 vs 发票净额（M63） */
  invoicedMismatchCount?: number
  invoicedMismatch?: string[]
}

export interface SubcontractSettlementResponse {
  asOf?: string
  rows?: SubcontractSettlementRow[]
  total?: SubcontractSettlementTotals
  check?: SubcontractSettlementCheck
}

/** 加工费结算：按供应商汇总（合计跟筛选，页面自证） */
export const subcontractSettlementReport = (params: { asOf?: string; supplierId?: number; onlyUnpaid?: boolean }):
  Promise<SubcontractSettlementResponse> =>
  request.get('/v1/reports/subcontract/settlement', { params })

/** 加工费结算下钻：某供应商的收货单明细 */
export const subcontractSettlementLines = (params: { supplierId: number; asOf?: string }):
  Promise<SubcontractSettlementLine[]> =>
  request.get('/v1/reports/subcontract/settlement/lines', { params })
