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
  /** 已付加工费（只算加工费，不含料钱） */
  paidProcessingAmount?: number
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
