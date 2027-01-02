import request from './request'

export interface SalesItem {
  id?: string
  materialId?: string
  quantity?: number
  price?: number
  /** M146 金额口径（行快照，继承订单）：INCLUSIVE 单价含税 / EXCLUSIVE 单价不含税 */
  taxMode?: string
  /** 金额（含税总价，M145 D3：语义与之前一致） */
  amount?: number
  /** M145 税率快照（0.13 = 13%）：提交时留空 = 后端取物料默认税率；0 = 不征税 */
  taxRate?: number | null
  /** M145 价内拆分出的不含税金额与税额（后端算，前端只展示；历史行可能为 null） */
  netAmount?: number | null
  taxAmount?: number | null
  deliveredQty?: number
  deliveryDate?: string
  /** 承诺交货日（M28 由 MES 交期承诺回写，不参与 MRP） */
  promisedDate?: string
  remark?: string
}

export interface SalesOrder {
  id?: string
  docNo?: string
  customerId?: string
  orderDate?: string
  deliveryDate?: string
  /** 账期天数，覆盖客户默认；null = 用客户账期（M38） */
  paymentDays?: number
  totalAmount?: number
  /** M146 金额口径（单据级）：INCLUSIVE 单价含税（默认）/ EXCLUSIVE 单价不含税 */
  taxMode?: string
  status?: string
  auditTime?: string
  /** 签单人（M84）。改单留空 = 不修改；已出库的订单不允许改 */
  salesmanId?: string
  /** 只读展示：签单人姓名（后端回填） */
  salesmanName?: string
  /** 来源销售报价单（M48，转单生成时写入） */
  sourceQuotationId?: string
  sourceQuotationNo?: string
  remark?: string
  latestPromiseDate?: string
  promiseLateCount?: number
  /** 未交完且承诺日已过的行数（M29） */
  promiseOverdueCount?: number
  /** 上述逾期行里最大的逾期天数（M29）；0 表示无逾期 */
  promiseOverdueDays?: number
  items?: SalesItem[]
}

export function listSalesOrders(params: {
  pageNum: number
  pageSize: number
  keyword?: string
  status?: string
  /** OVERDUE / DUE_SOON：按承诺状态筛订单（M29） */
  promiseStatus?: string
}) {
  return request.get('/v1/sales/orders', { params })
}

// ---------------- 承诺履约（M29） ----------------

export interface LateBucket {
  bucket: string
  lines: number
}

export interface PromiseBasisRow {
  dimKey: string
  dimCode?: string | null
  dimName?: string
  lines: number
  closedLines: number
  onTimeLines: number
  lateLines: number
  attainmentRate?: number | null
  avgLateDays?: number | null
  openOverdueLines: number
  openDueSoonLines: number
}

export interface PromiseAttainment {
  from?: string
  to?: string
  dueSoonDays?: number
  /** REQUEST 客户要求日 / COMMIT 我方承诺日（M141） */
  basis?: 'REQUEST' | 'COMMIT'
  /** NONE / CUSTOMER / MATERIAL / SALESMAN（M141） */
  dimension?: 'NONE' | 'CUSTOMER' | 'MATERIAL' | 'SALESMAN'
  /** 维度聚合行；dimension = NONE 时为空数组 */
  rows?: PromiseBasisRow[]
  /** 未填基准日的行数（COMMIT 基准下即「承诺没留痕」的行） */
  missingBasisLines?: number
  missingBasisAmount?: number
  /** 随订单关闭而终止的未发完行数 */
  closedUnfinishedLines?: number
  promisedLines?: number
  closedLines?: number
  onTimeLines?: number
  lateLines?: number
  /** null 表示区间内没有已结案的承诺行（不是 0） */
  attainmentRate?: number | null
  avgLateDays?: number | null
  maxLateDays?: number
  openLines?: number
  openOverdueLines?: number
  openDueSoonLines?: number
  noDeliveryDateLines?: number
  byLateBucket?: LateBucket[]
}

export interface PromiseLine {
  orderId?: string
  orderNo?: string
  orderDate?: string
  orderStatus?: string
  customerId?: string
  customerName?: string
  orderItemId?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  unit?: string
  quantity?: number
  deliveredQty?: number
  deliveryDate?: string
  promisedDate?: string
  lastDeliveryDate?: string
  status?: string
  overdueDays?: number
}

/** 履约达成率汇总：区间按所选基准日归集（M29 承诺日 / M141 双基准） */
export function promiseAttainment(params: {
  from?: string
  to?: string
  /** 不传按 COMMIT（既有契约）；页面默认显式传 REQUEST */
  basis?: 'REQUEST' | 'COMMIT'
  dimension?: 'NONE' | 'CUSTOMER' | 'MATERIAL' | 'SALESMAN'
  keyword?: string
}) {
  return request.get('/v1/sales/promises/attainment', { params })
}

/** 承诺行清单（只回未结案的行），逾期天数按所选基准算 */
export function promiseLines(params: {
  status: string
  dueSoonDays?: number
  pageNum: number
  pageSize: number
  keyword?: string
  basis?: 'REQUEST' | 'COMMIT'
}) {
  return request.get('/v1/sales/promises/lines', { params })
}

export function getSalesOrder(id: string | number) {
  return request.get(`/v1/sales/orders/${id}`)
}

export function createSalesOrder(data: SalesOrder) {
  return request.post('/v1/sales/orders', data)
}

export function updateSalesOrder(id: string | number, data: SalesOrder) {
  return request.put(`/v1/sales/orders/${id}`, data)
}

export function deleteSalesOrder(id: string | number) {
  return request.delete(`/v1/sales/orders/${id}`)
}

export function submitSalesOrder(id: string | number) {
  return request.post(`/v1/sales/orders/${id}/submit`)
}

export function approveSalesOrder(id: string | number) {
  return request.post(`/v1/sales/orders/${id}/approve`)
}

export function rejectSalesOrder(id: string | number, comment?: string) {
  return request.post(`/v1/sales/orders/${id}/reject`, { comment })
}

/** 驳回回草稿：便于重新编辑或删除 */
export function reopenSalesOrder(id: string | number) {
  return request.post(`/v1/sales/orders/${id}/reopen`)
}

export function closeSalesOrder(id: string | number) {
  return request.post(`/v1/sales/orders/${id}/close`)
}

// ---------------- 销售出库单 ----------------

export interface DeliveryItem {
  id?: string
  orderItemId?: string
  materialId?: string
  materialName?: string
  quantity?: number
  price?: number
  /** 金额（含税） */
  amount?: number
  /** 税率：继承订单行快照，后端回填，前端不用传（M145） */
  taxRate?: number | null
  netAmount?: number | null
  taxAmount?: number | null
  remark?: string
}

export interface SalesDelivery {
  id?: string
  docNo?: string
  orderId?: string
  /** 来源销售订单号（后端回填，展示用） */
  orderNo?: string
  customerId?: string
  warehouseId?: string
  deliveryDate?: string
  totalQty?: number
  status?: string
  auditTime?: string
  remark?: string
  items?: DeliveryItem[]
}

export function listDeliveries(params: { pageNum: number; pageSize: number; keyword?: string; status?: string; orderNo?: string }) {
  return request.get('/v1/sales/deliveries', { params })
}

export function getDelivery(id: string | number) {
  return request.get(`/v1/sales/deliveries/${id}`)
}

export function createDelivery(data: SalesDelivery) {
  return request.post('/v1/sales/deliveries', data)
}

export function approveDelivery(id: string | number) {
  return request.post(`/v1/sales/deliveries/${id}/approve`)
}

export function deleteDelivery(id: string | number) {
  return request.delete(`/v1/sales/deliveries/${id}`)
}

// ---------------- 销售退货单（M44） ----------------

/** 明细行：售价（price/amount）与成本（unitCost/costAmount）是两个口径，前端不要混算 */
export interface SalesReturnItem {
  id?: string
  returnId?: string
  deliveryItemId?: string
  deliveryId?: string
  orderItemId?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  deliveryDocNo?: string
  batchNo?: string
  quantity?: number
  /** 原出库单价（含税） */
  price?: number
  amount?: number
  /** 税率（继承来源出库行，后端回填，M145） */
  taxRate?: number | null
  netAmount?: number | null
  taxAmount?: number | null
  unitCost?: number
  costAmount?: number
  /** 来源出库行退货前的出库量 / 已退量（快照） */
  outboundQty?: number
  returnedQty?: number
  remark?: string
}

export interface SalesReturn {
  id?: string
  docNo?: string
  deliveryId?: string
  /** 来源销售出库单号（后端冗余，列表直接展示） */
  deliveryDocNo?: string
  customerId?: string
  customerName?: string
  warehouseId?: string
  warehouseName?: string
  returnDate?: string
  /** QUALITY / WRONG_ITEM / OVER_DELIVERY / PRICE / OTHER */
  returnReason?: string
  totalQty?: number
  /** 售价口径合计（冲应收/收入） */
  totalAmount?: number
  /** 成本口径合计（回冲 6401） */
  totalCost?: number
  status?: string
  auditTime?: string
  rejectReason?: string
  remark?: string
  items?: SalesReturnItem[]
}

/** 可退出库行：只回「出库单已审核 + 可退 > 0」的行，前端不自己算 */
export interface SalesReturnableLine {
  deliveryItemId: string
  deliveryId: string
  deliveryDocNo: string
  customerId: string
  warehouseId: string
  orderItemId?: string
  materialId: string
  materialCode: string
  materialName: string
  batchNo?: string
  outboundQty: number
  returnedQty: number
  returnableQty: number
  price: number
  /** 序列号清单（M65，仅前端草稿态）：退几件就填几个号，保存时随 items 提交 */
  serialNos?: string
}

export function listSalesReturns(params: {
  pageNum: number; pageSize: number; keyword?: string; status?: string; customerId?: string
}) {
  return (request.get('/v1/sales/returns', { params }) as unknown) as Promise<{ records: SalesReturn[]; total: number }>
}

export function getSalesReturn(id: string | number) {
  return request.get(`/v1/sales/returns/${id}`) as unknown as Promise<{ order: SalesReturn; items: SalesReturnItem[] }>
}

export function listSalesReturnableLines(deliveryId: string, keyword?: string) {
  return request.get('/v1/sales/returns/returnable-lines', {
    params: { deliveryId, keyword }
  }) as unknown as Promise<SalesReturnableLine[]>
}

export function createSalesReturn(data: {
  deliveryId: string; customerId?: string; warehouseId?: string; returnDate?: string
  returnReason?: string; remark?: string
  items: { deliveryItemId: string; quantity: number; remark?: string; serialNos?: string }[]
}) {
  return request.post('/v1/sales/returns', data)
}

export function approveSalesReturn(id: string | number) {
  return request.post(`/v1/sales/returns/${id}/approve`)
}

export function rejectSalesReturn(id: string | number, comment?: string) {
  return request.post(`/v1/sales/returns/${id}/reject`, { comment })
}

export function closeSalesReturn(id: string | number) {
  return request.post(`/v1/sales/returns/${id}/close`)
}

export function deleteSalesReturn(id: string | number) {
  return request.delete(`/v1/sales/returns/${id}`)
}

// ---------------- 客户信用（M47） ----------------

/** 预检结果：level=NONE 不控 / OK 额度内 / WARN 超限放行 / BLOCK 超限拒绝 / OVERDUE 逾期拒绝 */
export interface CreditCheckResult {
  allowed: boolean
  level?: 'NONE' | 'OK' | 'WARN' | 'BLOCK' | 'OVERDUE'
  /** 额度（0 = 不控） */
  limitAmount?: number
  /** 已占用 = 未结应收 + 已审核未交订单（不含本次） */
  exposure?: number
  /** 可用 = 额度 − 已占用；额度 0 时为 null */
  available?: number | null
  overdueDays?: number
  overdueAmount?: number
  overdueCount?: number
  /** allowed=false 时就是给销售看的原话（含额度/已占/本单/超出四个数） */
  message?: string
}

export interface CreditViewRow {
  customerId: string
  code: string
  name: string
  creditLimit: number
  /** WARN / BLOCK */
  creditCheck: string
  creditOverdueDays: number
  creditDays?: number
  unsettledAmount: number
  openOrderAmount: number
  exposure: number
  /** 额度 0（不控）时为 null，不要当 0 用 */
  available?: number | null
  /** 占用率 %，允许 > 100；额度 0 时为 null */
  usageRate?: number | null
  overdueAmount: number
  maxOverdueDays: number
  overdueCount: number
  openReceivableCount: number
}

export interface CreditReceivableRow {
  docNo: string
  bizNo?: string
  dueDate?: string
  amount: number
  settledAmount: number
  unsettled: number
  status: string
  overdueDays: number
}

export interface CreditOpenOrderRow {
  docNo: string
  orderDate?: string
  totalAmount: number
  remainingAmount: number
  /** 还有剩余量的行数（不是数量合计） */
  remainingLines: number
}

export interface CreditDetail {
  snapshot: CreditViewRow
  receivables: CreditReceivableRow[]
  openOrders: CreditOpenOrderRow[]
}

export interface CreditViewPage {
  records: CreditViewRow[]
  total: number
  /** true = 客户数超过扫描上限被截断，total 只代表参与计算的客户数 */
  truncated: boolean
}

export function listCreditView(params: {
  pageNum: number
  pageSize: number
  keyword?: string
  onlyOver?: boolean
  onlyOverdue?: boolean
}) {
  return (request.get('/v1/sales/credit', { params }) as unknown) as Promise<CreditViewPage>
}

/** 预检：选客户 / 改数量时画额度条；订单编辑页传 excludeOrderId 排除自身 */
export function checkCredit(params: { customerId: string; amount?: number; excludeOrderId?: string }) {
  return (request.get('/v1/sales/credit/check', { params }) as unknown) as Promise<CreditCheckResult>
}

export function getCreditDetail(customerId: string) {
  return (request.get(`/v1/sales/credit/${customerId}`) as unknown) as Promise<CreditDetail>
}

/** 唯一的额度写入口：只改三列，不碰账期（creditDays） */
export function updateCustomerCredit(
  id: string,
  data: { creditLimit: number; creditCheck: string; creditOverdueDays: number }
) {
  return request.put(`/v1/base/customers/${id}/credit`, data)
}

// ---------------- 客户信用放行（M103） ----------------

export interface CreditRelease {
  id?: string
  docNo?: string
  /** DRAFT / SUBMITTED / APPROVED / REJECTED / CLOSED */
  status?: string
  customerId?: string
  customerCode?: string
  customerName?: string
  orderId?: string
  orderDocNo?: string
  /** 放行金额 = 敞口 + 本单 − 额度（审批时冻结，之后额度/应收再变也不改这一行） */
  releaseAmount?: number
  orderAmount?: number
  exposureAmount?: number
  limitAmount?: number
  reason?: string
  validUntil?: string
  approvedAt?: string
  closedAt?: string
  closeReason?: string
  remark?: string
  /** 派生：APPROVED 且未过期 */
  effective?: boolean
  /** 派生：APPROVED + 已过期（页面显示「已过期」，库里状态仍是 APPROVED） */
  expired?: boolean
  createdTime?: string
  createdBy?: string
  updatedTime?: string
}

export function listCreditReleases(params: {
  pageNum: number
  pageSize: number
  status?: string
  keyword?: string
}) {
  return (request.get('/v1/sales/credit-releases', { params }) as unknown) as Promise<{
    records: CreditRelease[]
    total: number
  }>
}

export function getCreditRelease(id: string) {
  return (request.get(`/v1/sales/credit-releases/${id}`) as unknown) as Promise<CreditRelease>
}

/** 订单页信用条用：该订单当前是否有生效放行单（放宽给 sales:order / sales:delivery） */
export function getActiveRelease(orderId: string) {
  return (request.get('/v1/sales/credit-releases/active', { params: { orderId } }) as unknown) as Promise<{
    active: boolean
    id?: string
    docNo?: string
    validUntil?: string
    releaseAmount?: number
  }>
}

export function createCreditRelease(data: { orderId: string; validUntil?: string; reason: string; remark?: string }) {
  return request.post('/v1/sales/credit-releases', data)
}

export function updateCreditRelease(
  id: string,
  data: { orderId: string; validUntil?: string; reason: string; remark?: string }
) {
  return request.put(`/v1/sales/credit-releases/${id}`, data)
}

export function submitCreditRelease(id: string) {
  return request.post(`/v1/sales/credit-releases/${id}/submit`)
}

export function approveCreditRelease(id: string) {
  return request.post(`/v1/sales/credit-releases/${id}/approve`)
}

export function rejectCreditRelease(id: string, comment: string) {
  return request.post(`/v1/sales/credit-releases/${id}/reject`, null, { params: { comment } })
}

export function closeCreditRelease(id: string, reason: string) {
  return request.post(`/v1/sales/credit-releases/${id}/close`, null, { params: { reason } })
}

export function deleteCreditRelease(id: string) {
  return request.delete(`/v1/sales/credit-releases/${id}`)
}

// ---------------- 客户价格协议（M135） ----------------

export interface PriceAgreement {
  id?: string
  customerId?: string
  customerName?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  /** 本档数量下界（含），上界由下一档隐式封顶 */
  minQty?: number
  price?: number
  validFrom?: string
  validTo?: string
  /** ENABLED / DISABLED */
  status?: string
  remark?: string
  updatedTime?: string
}

export function listPriceAgreements(params: {
  pageNum: number
  pageSize: number
  keyword?: string
  customerId?: string
  materialId?: string
  status?: string
}) {
  return request.get('/v1/sales/price-agreements', { params })
}

export function getPriceAgreement(id: string) {
  return request.get(`/v1/sales/price-agreements/${id}`)
}

export function savePriceAgreement(data: Partial<PriceAgreement>, id?: string) {
  return id
    ? request.put(`/v1/sales/price-agreements/${id}`, data)
    : request.post('/v1/sales/price-agreements', data)
}

export function setPriceAgreementStatus(id: string, status: 'ENABLED' | 'DISABLED') {
  return request.post(`/v1/sales/price-agreements/${id}/status`, null, { params: { status } })
}

export function deletePriceAgreement(id: string) {
  return request.delete(`/v1/sales/price-agreements/${id}`)
}

/** 取价结果：AGREEMENT 协议价 / MATERIAL 物料参考价 / NONE 无价 */
export interface PriceQuote {
  price: number
  source: 'AGREEMENT' | 'MATERIAL' | 'NONE'
  agreementId?: string
  agreementPrice?: number
  minQty?: number
  validFrom?: string
  validTo?: string
  materialPrice?: number
}

export function quotePrice(params: {
  customerId?: string
  materialId?: string
  quantity?: number
  date?: string
}) {
  return request.get('/v1/sales/price-agreements/quote', { params })
}
