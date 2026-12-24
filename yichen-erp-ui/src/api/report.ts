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
  /** 不记账（中性）桶：调拨 + 库存状态转移，成对 ±、净额恒 0（M56） */
  neutralAmount?: number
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

export interface TransScopeRow {
  transType?: string
  /** 中文名；未登记类型为 null，页面回落显示原码 */
  transTypeName?: string | null
  /** BOOKED / NEUTRAL / UNBOOKED */
  scope?: string
  registered?: boolean
  lineCount?: number
  qty?: number
  amount?: number
}

export interface TransScopeResponse {
  from?: string
  to?: string
  warehouseId?: number
  rows?: TransScopeRow[]
  bookedAmount?: number
  neutralAmount?: number
  unbookedAmount?: number
  /** 尚未登记记账口径的类型码 */
  unknownTypes?: string[]
  /** 中性流水净额；带仓库过滤时为 null（调拨的一对腿被拆开） */
  neutralNetCheck?: number | null
  note?: string
}

export function valuationReport(params: { asOf?: string; warehouseId?: number; materialId?: number }) {
  return request.get('/v1/reports/inventory/valuation', { params })
}

/**
 * 记账范围自检（M56）：区间内每种库存流水类型该不该记总账，以及有没有没登记口径的新类型。
 * 流量口径 [from, to)，与估值表的时点口径不是同一件事。
 */
export function transScopeReport(params: { from?: string; to?: string; warehouseId?: number }) {
  return request.get('/v1/reports/inventory/trans-scope', { params })
}

export interface VoucherGapRow {
  /** MISSING / VOIDED / AMOUNT_DIFF / ORPHAN / UNKEYED */
  status?: string
  statusName?: string
  family?: string
  familyName?: string
  bizType?: string | null
  bizId?: number | null
  bizNo?: string | null
  /** 库存流水带符号金额 */
  invAmount?: number
  /** 凭证金额（只算 POSTED） */
  glAmount?: number
  /** 总账 − 库存（与估值页差异同向） */
  diff?: number
  voucherNos?: string | null
  voucherStatus?: string | null
  invLineCount?: number
}

export interface VoucherGapBucket extends VoucherGapRow {
  docCount?: number
}

export interface VoucherGapResponse {
  asOf?: string
  family?: string | null
  rows?: VoucherGapRow[]
  buckets?: VoucherGapBucket[]
  docCount?: number
  matchedCount?: number
  mismatchedCount?: number
  /** 缺口合计（总账 − 库存），应与 bookedVariance 相等 */
  gapAmount?: number
  /** 按族过滤时为 null */
  bookedVariance?: number | null
  reconciled?: boolean
  truncated?: boolean
  note?: string
}

/**
 * 单据级缺口对账（M57）：把「存货科目与账面不平」落到具体单据。
 * 只读，不补账；按族过滤时不与估值差异比对（bookedVariance 为 null）。
 */
export function voucherGapReport(params: { asOf?: string; family?: string; limit?: number }) {
  return request.get('/v1/reports/inventory/voucher-gap', { params })
}

/* ---------------- M59-A 工单成本 ---------------- */

/** 工单成本表一行：一张工单的一个产出成品 */
export interface WorkOrderCostRow {
  workOrderNo?: string
  materialId?: number
  materialCode?: string
  materialName?: string
  quantity?: number
  materialCost?: number
  laborCost?: number
  overheadCost?: number
  laborMinutes?: number
  /** 入账金额 − 三项分项之和（单价四舍五入的尾差） */
  roundingDiff?: number
  adjustAmount?: number
  adjustCount?: number
  /** 实际成本 = 入账金额 + 重估差额 */
  actualCost?: number
  unitCost?: number
  returnQty?: number
  returnAmount?: number
  /** V63 之前的老流水没有分项，页面显示「-」而不是 ¥0.00 */
  componentMissing?: boolean
  /** 有完工数量但料工费全 0（暂估价） */
  abnormal?: boolean
  firstTime?: string
  lastTime?: string
}

export interface WorkOrderCostSummary {
  workOrderCount?: number
  quantity?: number
  materialCost?: number
  laborCost?: number
  overheadCost?: number
  adjustAmount?: number
  actualCost?: number
  returnAmount?: number
  abnormalCount?: number
}

export interface WorkOrderCostResponse {
  period?: string
  total?: number
  pageNum?: number
  pageSize?: number
  records?: WorkOrderCostRow[]
  /** 当前筛选结果的合计（与 M50 账龄同口径） */
  summary?: WorkOrderCostSummary
}

/** 某工单的分批入库明细 */
export interface WorkOrderBatch {
  transId?: number
  batchNo?: string
  quantity?: number
  costAmount?: number
  unitCost?: number
  transTime?: string
}

/** 工单成本表（M59-A）：料 / 工 / 费分项 + 成本重估差额 */
export function workOrderCostReport(params: {
  period?: string; keyword?: string; onlyAbnormal?: boolean; pageNum?: number; pageSize?: number
}) {
  return request.get('/v1/reports/production/work-order-cost', { params })
}

/** 某工单的分批入库明细（成本重估按流水粒度，所以能按批看） */
export function workOrderBatches(workOrderNo: string) {
  return request.get(`/v1/reports/production/work-order-cost/${encodeURIComponent(workOrderNo)}/batches`)
}
