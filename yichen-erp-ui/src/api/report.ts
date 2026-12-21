import request from './request'

export interface AgingRow {
  partnerId?: number
  partnerName?: string
  total?: number
  notDue?: number
  d1To30?: number
  d31To60?: number
  d61To90?: number
  over90?: number
  invoiceCount?: number
}

export interface AgingResponse {
  type?: 'AR' | 'AP'
  asOf?: string
  total?: number
  notDue?: number
  d1To30?: number
  d31To60?: number
  d61To90?: number
  over90?: number
  invoiceCount?: number
  rows?: AgingRow[]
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

export function agingReport(params: { type: 'AR' | 'AP'; asOf?: string }) {
  return request.get('/v1/reports/aging', { params })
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
