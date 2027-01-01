import request from './request'

/** 账龄类型：应收 / 应付（M50 起与后端一致，不再用 AR/AP） */
export type AgingType = 'RECEIVABLE' | 'PAYABLE'
/** 账龄基准：按业务日期（出库/入库日）/ 按到期日 */
export type AgingBasis = 'BIZ_DATE' | 'DUE_DATE'

/** 账龄汇总的一行：一个往来单位的四档分布（四档之和恒等于 outstanding） */
export interface AgingPartnerRow {
  partnerId?: string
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
  id?: string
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
  materialId?: string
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
  materialId?: string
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
  partnerId?: string
  keyword?: string
  minOutstanding?: number
  onlyOverdue?: boolean
}) {
  return request.get('/v1/reports/aging', { params })
}

export interface AgingSalesmanRow {
  salesmanId?: string | null
  salesmanName?: string
  salesmanStatus?: string | null
  bucket0To30?: number
  bucket31To60?: number
  bucket61To90?: number
  bucketOver90?: number
  outstanding?: number
  overdueAmount?: number
  maxOverdueDays?: number
  openCount?: number
}

export interface AgingSalesmanTotal {
  bucket0To30?: number
  bucket31To60?: number
  bucket61To90?: number
  bucketOver90?: number
  outstanding?: number
  overdueAmount?: number
  openCount?: number
  salesmanCount?: number
}

export interface AgingSalesmanSummary {
  asOf?: string
  basis?: string
  type?: string
  rows?: AgingSalesmanRow[]
  total?: AgingSalesmanTotal
  truncated?: boolean
}

/**
 * 按业务员的应收账龄（M84）。
 *
 * <p>与 {@link agingReport} 是同一份未结金额算法、不同的聚合键：两边的合计必须逐分相等，
 * 对不上就说明取数口分叉了。只支持应收——应付没有「采购员」主数据。
 */
export function agingBySalesmanReport(params: {
  asOf?: string
  basis?: AgingBasis
  keyword?: string
  minOutstanding?: number
  onlyOverdue?: boolean
}) {
  return request.get('/v1/reports/aging/by-salesman', { params })
}

export function agingDetailReport(params: {
  type?: AgingType
  partnerId: string
  asOf?: string
  basis?: AgingBasis
}) {
  return request.get('/v1/reports/aging/detail', { params })
}

export function purchasePriceReport(params: {
  materialId: string; from?: string; to?: string
}) {
  return request.get('/v1/reports/purchase-price', { params })
}

export function turnoverReport(params: { from?: string; to?: string }) {
  return request.get('/v1/reports/inventory-turnover', { params })
}

/* ---------------- M40 存货成本（明细账 + 结存估值） ---------------- */

export interface CostLedgerLine {
  transId?: string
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
  materialId?: string
  materialCode?: string
  materialName?: string
  unit?: string
  from?: string
  to?: string
  warehouseId?: string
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
  materialId?: string
  materialCode?: string
  materialName?: string
  spec?: string
  unit?: string
  category?: string
  warehouseId?: string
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
  materialId: string; warehouseId?: string; batchNo?: string; from?: string; to?: string
}) {
  return request.get('/v1/reports/inventory/cost-ledger', { params })
}

export interface TransScopeRow {
  transType?: string
  /** 中文名；未登记类型为 null，页面回落显示原码 */
  transTypeName?: string | null
  /** BOOKED / NEUTRAL / FIN_ONLY / UNBOOKED（M89 起四桶） */
  scope?: string
  registered?: boolean
  lineCount?: number
  qty?: number
  amount?: number
}

export interface TransScopeResponse {
  from?: string
  to?: string
  warehouseId?: string
  rows?: TransScopeRow[]
  bookedAmount?: number
  neutralAmount?: number
  /** 只进损益（有凭证但不动存货，如已发完批次的成本差异结转）；单列，不并入其它三桶 */
  finOnlyAmount?: number
  unbookedAmount?: number
  /** 尚未登记记账口径的类型码 */
  unknownTypes?: string[]
  /** 中性流水净额；带仓库过滤时为 null（调拨的一对腿被拆开） */
  neutralNetCheck?: number | null
  note?: string
}

export function valuationReport(params: { asOf?: string; warehouseId?: string; materialId?: string }) {
  return request.get('/v1/reports/inventory/valuation', { params })
}

/**
 * 记账范围自检（M56）：区间内每种库存流水类型该不该记总账，以及有没有没登记口径的新类型。
 * 流量口径 [from, to)，与估值表的时点口径不是同一件事。
 */
export function transScopeReport(params: { from?: string; to?: string; warehouseId?: string }) {
  return request.get('/v1/reports/inventory/trans-scope', { params })
}

export interface VoucherGapRow {
  /** MISSING / VOIDED / AMOUNT_DIFF / ORPHAN / UNKEYED */
  status?: string
  statusName?: string
  family?: string
  familyName?: string
  bizType?: string | null
  bizId?: string | null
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
  /** M131：这一行能不能「重记账」（缺凭证/凭证作废 + 有单号 + 非 0 金额 + 该族已登记模板） */
  repairable?: boolean
  /** M131：重记账后新凭证的凭证号，已有值说明修过了 */
  rebookedVoucherNo?: string | null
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

/** 重记账结果一行（M131） */
export interface StockGapRebookItem {
  docNo?: string
  /** VOIDED / MISSING */
  action?: string | null
  /** CREATED / SKIPPED / SKIPPED_ZERO / FAILED */
  result?: string
  amount?: number
  voucherDocNo?: string | null
  reason?: string | null
  /** 跨期落账的原期间（M133，如 2026-12）；null 表示按原业务日期落账 */
  carriedFrom?: string | null
  /** 跨期后实际落账的期间（如 2027-01） */
  carriedTo?: string | null
}

export interface StockGapRebookResult {
  asOf?: string
  requested?: number
  repaired?: number
  skipped?: number
  skippedZeroAmount?: number
  failed?: number
  repairedAmount?: number
  /** 其中因原期间已关账而记入当期的张数（M133） */
  carriedForward?: number
  message?: string
  items?: StockGapRebookItem[]
}

/**
 * 存货缺口单据重记账（M131）：作废的照抄原凭证重出、缺失的按族模板重出；复跑幂等。
 * 传 docNos 只处理点到的单号，不传则处理台账上全部可修项。
 */
export function stockGapRebook(data: { asOf?: string; docNos?: string[] }) {
  return request.post('/v1/finance/stock-gap/rebook', data)
}

/* ---------------- M59-A 工单成本 ---------------- */

/** 工单成本表一行：一张工单的一个产出成品 */
export interface WorkOrderCostRow {
  workOrderNo?: string
  materialId?: string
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
  transId?: string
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

// ---------------- 存货库龄与呆滞分析（M72） ----------------

/** 库龄分层里的一段：同一入库批次被后续出库按 FIFO 消耗后剩下的一块 */
export interface AgingLayer {
  /** 入库时间；空表示「无入库日期」层（台账比流水多出来的量） */
  inTime?: string
  qty?: number
  ageDays?: number
  bucket?: string
  bizNo?: string
}

/** 一个库龄档位的汇总；`rowCount` 之和 ≥ 明细行数（跨档行会在多档各计一次） */
export interface AgingBucket {
  bucket?: string
  qty?: number
  amount?: number
  rowCount?: number
}

export interface StockAgingRow {
  materialId?: string
  materialCode?: string
  materialName?: string
  unit?: string
  warehouseId?: string
  warehouseName?: string
  batchNo?: string
  stockQty?: number
  costPrice?: number
  amount?: number
  /** 质检 / 冻结 / 锁定三个桶只做只读展示，不进库龄 */
  qcQty?: number
  blockedQty?: number
  lockedQty?: number
  oldestAgeDays?: number | null
  newestAgeDays?: number | null
  weightedAgeDays?: number | null
  oldestBucket?: string
  layerCount?: number
  ageDetail?: AgingLayer[]
  lastOutDate?: string | null
  idleDays?: number | null
  idleTag?: string
  /** 台账 − 回放：正 = 台账多（历史直改台账），负 = 流水多（先出后入） */
  reconQty?: number
  overIssuedQty?: number
  hasNoDateLayer?: boolean
}

export interface StockAgingResponse {
  asOf?: string
  pageNum?: number
  pageSize?: number
  total?: number
  rows?: StockAgingRow[]
  buckets?: AgingBucket[]
  /** 对账口径：只随「仓库 + 关键字」变 */
  ledgerTotalQty?: number
  ledgerTotalAmount?: number
  /** 页面口径：整行数量，跨档行会让它大于某档的数字 */
  filteredQty?: number
  filteredAmount?: number
  reconQty?: number
  overIssuedQty?: number
  qcQty?: number
  blockedQty?: number
  lockedQty?: number
  slowQty?: number
  slowAmount?: number
  slowRowCount?: number
  deadQty?: number
  deadAmount?: number
  deadRowCount?: number
  unknownQty?: number
  unknownAmount?: number
  unknownRowCount?: number
  txCount?: number
  txLimitExceeded?: boolean
}

/** 存货库龄与呆滞分析（M72）：单接口，一次回放给明细 + 六档汇总 + 两套合计 */
export function stockAging(params: {
  warehouseId?: string; keyword?: string; bucket?: string; idleTag?: string
  sort?: string; pageNum?: number; pageSize?: number
}) {
  return request.get('/v1/reports/stock/aging', { params })
}

/* ---------------- M113 按仓库存趋势（仓级日快照） ---------------- */

export interface WarehouseDayPoint {
  date: string
  qty?: number
  value?: number
}

export interface WarehouseTrendRow {
  warehouseId?: string
  warehouseCode?: string
  warehouseName?: string
  /** 台账里 warehouse_id 为空/0 的行归这一行，永远排最后 */
  unspecified?: boolean
  endQty?: number
  endQcQty?: number
  endBlockedQty?: number
  endValue?: number
  avgValue?: number
  saleCost?: number
  /** 销货成本或平均库存为 0 时无意义，后端给 null（不是 0） */
  turnoverDays?: number | null
  sharePercent?: number
  points?: WarehouseDayPoint[]
}

export interface WarehouseTrendResponse {
  from?: string
  to?: string
  periodDays?: number
  backfilled?: number
  totalEndValue?: number
  totalAvgValue?: number
  totalSaleCost?: number
  rows?: WarehouseTrendRow[]
}

export function warehouseTrend(params: { from: string; to: string; warehouseIds?: string[] }) {
  // 逗号串而非 a[]=1&a[]=2：Spring 的 List<Long> 能直接绑定 "1,2"，与本项目其他多选参数一致
  const { warehouseIds, ...rest } = params
  return request.get('/v1/reports/stock/warehouse-trend', {
    params: { ...rest, warehouseIds: warehouseIds && warehouseIds.length ? warehouseIds.join(',') : undefined }
  })
}

/** 生产成本月结与在制品对账（M76）：单接口，一次返回期间流动 + 累计流动 + 三科目对账 + 异常 */
export function productionCostSummary(period?: string) {
  return request.get('/v1/reports/production/cost-summary', { params: { period } })
}

/** 库存台账核对明细行（M88） */
export interface LedgerReconcileLine {
  id?: string
  lineNo?: number
  materialId?: string
  materialCode?: string
  materialName?: string
  warehouseId?: string
  warehouseName?: string
  batchNo?: string
  stockQty?: number
  stockQcQty?: number
  stockBlockedQty?: number
  replayQty?: number
  replayQcQty?: number
  replayBlockedQty?: number
  qtyDiff?: number
  stockPrice?: number
  stockAmount?: number
  replayAmount?: number
  amountDiff?: number
  diffType?: string
  fixable?: boolean
  status?: string
  oldQty?: number
  newQty?: number
  oldPrice?: number
  newPrice?: number
  remark?: string
}

/** 库存台账核对单（M88） */
export interface LedgerReconcileView {
  id?: string
  docNo?: string
  status?: string
  asOf?: string
  totalStockAmount?: number
  totalReplayAmount?: number
  totalGlAmount?: number
  diffStockReplay?: number
  diffReplayGl?: number
  diffStockGl?: number
  lineCount?: number
  fixableCount?: number
  unfixableCount?: number
  glAvailable?: boolean
  afterDiffStockReplay?: number
  afterLineCount?: number
  remark?: string
  lines?: LedgerReconcileLine[]
}

/** 生成核对单（预演落盘）：三本账合计 + 两两差异 + 逐行差异 */
export function previewLedgerReconcile() {
  return request.post('/v1/inventory/ledger-reconcile/preview', {})
}

/** 某张核对单（含明细与实时复算） */
export function getLedgerReconcile(reconcileId: string) {
  return request.get('/v1/inventory/ledger-reconcile', { params: { reconcileId } })
}

/** 最近一次已纠正的核对单；没有则返回当前实时差异的空壳 */
export function latestLedgerReconcile() {
  return request.get('/v1/inventory/ledger-reconcile/latest')
}

/** 执行纠正：只改台账，不出凭证 */
export function applyLedgerReconcile(reconcileId: string, lineIds?: string[]) {
  return request.post(`/v1/inventory/ledger-reconcile/${reconcileId}/apply`, { lineIds })
}

/** 反做：把纠正前的值写回 */
export function rollbackLedgerReconcile(reconcileId: string) {
  return request.post(`/v1/inventory/ledger-reconcile/${reconcileId}/rollback`, {})
}

// ---------------------------------------------------------------- 供应商绩效（M137）

/** 逾期交付明细：一行订单只出一条（首批准时/逾期为准，设计 D5） */
export interface SupplierLateItem {
  orderDocNo?: string
  materialCode?: string
  materialName?: string
  dueDate?: string
  firstReceiveDate?: string
  daysLate?: number
  quantity?: number
  receivedQty?: number
  /** LATE = 首批就晚；PARTIAL_LATE = 首批准时但至今收不齐且交期已过 */
  reason?: 'LATE' | 'PARTIAL_LATE'
}

/** 价格偏差明细：只有偏差绝对值 ≥ 阈值才下发，避免几十条 0.03% 噪声 */
export interface SupplierDeviationItem {
  receiveDocNo?: string
  receiveDate?: string
  materialCode?: string
  materialName?: string
  quantity?: number
  price?: number
  agreementPrice?: number
  deviationRate?: number
  /** AGREEMENT_SNAPSHOT = 下单时的协议价快照；AGREEMENT_TABLE = 快照为空，回查协议表 */
  baseSource?: 'AGREEMENT_SNAPSHOT' | 'AGREEMENT_TABLE'
}

export interface SupplierPerformanceRow {
  supplierId?: string
  supplierCode?: string
  supplierName?: string
  dueRows?: number
  onTimeRows?: number
  lateRows?: number
  onTimeRate?: number | null
  noDueRows?: number
  openRows?: number
  partialLateRows?: number
  comparedRows?: number
  noAgreementRows?: number
  deviationRate?: number | null
  actualAmount?: number
  baseAmount?: number
  receiptAmount?: number
  returnAmount?: number
  returnRate?: number | null
  deliveryScore?: number | null
  priceScore?: number | null
  returnScore?: number | null
  totalScore?: number | null
  grade?: string
  missingDims?: string[]
  sampleWarning?: boolean
  lateItems?: SupplierLateItem[]
  deviationItems?: SupplierDeviationItem[]
}

export interface SupplierPerformanceResponse {
  from?: string
  to?: string
  days?: number
  rows?: SupplierPerformanceRow[]
  supplierCount?: number
  totalReceiptAmount?: number
  totalReturnAmount?: number
  overallOnTimeRate?: number | null
  overallReturnRate?: number | null
  totalNoDueRows?: number
  totalOpenRows?: number
  sampleWarningCount?: number
}

/** 供应商绩效评分卡：交付准时率 + 价格偏差 + 退货率，实时算、不落库 */
export function supplierPerformance(params: { from?: string; to?: string; supplierId?: string }) {
  return request.get('/v1/reports/supplier-performance', { params })
}

// ---------------------------------------------------------------- M140 销售毛利分析

export interface SalesGrossMarginRow {
  dimension?: string
  dimKey?: string
  dimCode?: string | null
  dimName?: string | null
  lineCount?: number
  qty?: number
  revenue?: number
  cost?: number
  grossAmount?: number
  /** 毛利率（%）；分母 ≤ 0 时为 null，页面显示 —，不是 0.00 */
  grossMarginRate?: number | null
  costMissingLines?: number
  costMissingRevenue?: number
  unassignedLines?: number
  zeroRevenueLines?: number
}

export interface SalesGrossMarginResponse {
  from?: string
  to?: string
  dimension?: string
  keyword?: string | null
  rows?: SalesGrossMarginRow[]
  lineCount?: number
  totalQty?: number
  totalRevenue?: number
  totalCost?: number
  totalGrossAmount?: number
  totalGrossMarginRate?: number | null
  costMissingLines?: number
  costMissingRevenue?: number
  unassignedLines?: number
  unassignedRevenue?: number
  zeroRevenueLines?: number
  truncated?: boolean
  scannedLines?: number
}

/** 销售毛利分析：按出库行算已实现毛利（不含期末成本调整），四个维度实时聚合、不落库 */
export function salesGrossMargin(params: {
  from?: string
  to?: string
  dimension?: string
  keyword?: string
}) {
  return request.get('/v1/reports/sales-gross-margin', { params })
}
