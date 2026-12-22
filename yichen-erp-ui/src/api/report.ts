import request from './request'

/** 账龄类型：应收 / 应付（M50 起与后端一致，不再用 AR/AP） */
export type AgingType = 'RECEIVABLE' | 'PAYABLE'
/** 账龄基准：按业务日期（出库/入库日）/ 按到期日 */
export type AgingBasis = 'BIZ_DATE' | 'DUE_DATE'

/** 账龄汇总的一行：一个往来单位的四档分布（四档之和恒等于 outstanding） */
export interface AgingPartnerRow {
  partnerId?: number
  partnerCode?: string
  partnerName?: string
  bucket0To30?: number
  bucket31To60?: number
  bucket61To90?: number
  bucketOver90?: number
  /** 未结合计（截止日时点） */
  outstanding?: number
  /** 其中逾期金额 */
  overdueAmount?: number
  /** 最长逾期天数，全未逾期为 0 */
  maxOverdueDays?: number
  openCount?: number
}

export interface AgingTotal {
  bucket0To30?: number
  bucket31To60?: number
  bucket61To90?: number
  bucketOver90?: number
  outstanding?: number
  overdueAmount?: number
  openCount?: number
  partnerCount?: number
}

export interface AgingSummary {
  asOf?: string
  basis?: AgingBasis
  type?: AgingType
  rows?: AgingPartnerRow[]
  /** 当前筛选结果的合计（被过滤掉的行不计入） */
  total?: AgingTotal
}

/** 账龄明细的一行（不返回 status：历史时点下「当前状态」会与未结金额自相矛盾） */
export interface AgingDetailRow {
  id?: number
  docNo?: string
  bizType?: string
  bizNo?: string
  bizDate?: string
  dueDate?: string
  amount?: number
  settledAmount?: number
  outstanding?: number
  ageDays?: number
  overdueDays?: number
}

export interface PriceTrendPoint {
  month?: string
  avgPrice?: number
  minPrice?: number
  maxPrice?: number
  quantity?: number
  amount?: number
  receiveCount?: number
}

export interface PriceTrendResponse {
  materialId?: number
  materialCode?: string
  materialName?: string
  unit?: string
  from?: string
  to?: string
  avgPrice?: number
  totalQuantity?: number
  totalAmount?: number
  points?: PriceTrendPoint[]
}

export interface TurnoverRow {
  materialId?: number
  materialCode?: string
  materialName?: string
  unit?: string
  outboundQty?: number
  outboundCost?: number
  stockQty?: number
  stockValue?: number
  avgStockValue?: number
  snapshotBased?: boolean
  turnoverRate?: number | null
  turnoverDays?: number | null
}

export interface TurnoverResponse {
  from?: string
  to?: string
  periodDays?: number
  totalOutboundCost?: number
  totalStockValue?: number
  totalAvgStockValue?: number
  snapshotMaterialCount?: number
  backfilled?: number
  materialCount?: number
  slowMovingCount?: number
  rows?: TurnoverRow[]
}

export function agingReport(params: {
  type?: AgingType
  asOf?: string
  basis?: AgingBasis
  partnerId?: number
  keyword?: string
  minOutstanding?: number
  onlyOverdue?: boolean
}) {
  return request.get('/v1/reports/aging', { params })
}

export function agingDetailReport(params: {
  type?: AgingType
  partnerId: number
  asOf?: string
  basis?: AgingBasis
}) {
  return request.get('/v1/reports/aging/detail', { params })
}

export function purchasePriceReport(params: {
  materialId: number; from?: string; to?: string
}) {
  return request.get('/v1/reports/purchase-price', { params })
}

export function turnoverReport(params: { from?: string; to?: string }) {
  return request.get('/v1/reports/inventory-turnover', { params })
}

/* ---------------- M40 存货成本（明细账 + 结存估值） ---------------- */

export interface CostLedgerLine {
  transId?: number
  transTime?: string
  docNo?: string
  transType?: string
  transTypeName?: string
  bizType?: string
  bizNo?: string
  /** 带符号数量：入库正、出库负、成本重估 0 */
  quantity?: number
  absQty?: number
  direction?: 'IN' | 'OUT' | 'ADJUST'
  /** 数量为 0（成本重估行）时为 null，不是 0 */
  unitCost?: number | null
  costAmount?: number
  balanceQty?: number
  balanceAmount?: number
  balanceUnitCost?: number | null
  stockStatus?: string
  qualityStatus?: string
  remark?: string
}

export interface CostLedgerResponse {
  materialId?: number
  materialCode?: string
  materialName?: string
  unit?: string
  from?: string
  to?: string
  warehouseId?: number
  warehouseName?: string
  batchNo?: string | null
  openingQty?: number
  openingAmount?: number
  lines?: CostLedgerLine[]
  closingQty?: number
  closingAmount?: number
  stockQty?: number
  stockAmount?: number
  qtyDiff?: number
  amountDiff?: number
  lineCount?: number
  note?: string
}

export interface ValuationRow {
  materialId?: number
  materialCode?: string
  materialName?: string
  spec?: string
  unit?: string
  category?: string
  warehouseId?: number
  warehouseCode?: string
  warehouseName?: string
  batchNo?: string
  qty?: number
  qcQty?: number
  blockedQty?: number
  totalQty?: number
  unitCost?: number | null
  amount?: number
}

export interface ValuationResponse {
  asOf?: string
  rows?: ValuationRow[]
  materialCount?: number
  lineCount?: number
  totalQty?: number
  totalAmount?: number
  bookedAmount?: number
  unbookedAmount?: number
  glAmount?: number
  openingGlAmount?: number
  variance?: number
  bookedVariance?: number
  balanced?: boolean
  note?: string
}

export function costLedgerReport(params: {
  materialId: number; warehouseId?: number; batchNo?: string; from?: string; to?: string
}) {
  return request.get('/v1/reports/inventory/cost-ledger', { params })
}

export function valuationReport(params: { asOf?: string; warehouseId?: number; materialId?: number }) {
  return request.get('/v1/reports/inventory/valuation', { params })
}
