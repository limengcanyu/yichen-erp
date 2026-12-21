import request from './request'

export interface SalesItem {
  id?: number
  materialId?: number
  quantity?: number
  price?: number
  amount?: number
  deliveredQty?: number
  deliveryDate?: string
  /** 承诺交货日（M28 由 MES 交期承诺回写，不参与 MRP） */
  promisedDate?: string
  remark?: string
}

export interface SalesOrder {
  id?: number
  docNo?: string
  customerId?: number
  orderDate?: string
  deliveryDate?: string
  /** 账期天数，覆盖客户默认；null = 用客户账期（M38） */
  paymentDays?: number
  totalAmount?: number
  status?: string
  auditTime?: string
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

export interface PromiseAttainment {
  from?: string
  to?: string
  dueSoonDays?: number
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
  orderId?: number
  orderNo?: string
  orderDate?: string
  orderStatus?: string
  customerId?: number
  customerName?: string
  orderItemId?: number
  materialId?: number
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

/** 达成率汇总：区间按承诺日归集 */
export function promiseAttainment(params: { from?: string; to?: string }) {
  return request.get('/v1/sales/promises/attainment', { params })
}

/** 承诺行清单（只回未结案的行） */
export function promiseLines(params: {
  status: string
  dueSoonDays?: number
  pageNum: number
  pageSize: number
  keyword?: string
}) {
  return request.get('/v1/sales/promises/lines', { params })
}

export function getSalesOrder(id: number) {
  return request.get(`/v1/sales/orders/${id}`)
}

export function createSalesOrder(data: SalesOrder) {
  return request.post('/v1/sales/orders', data)
}

export function updateSalesOrder(id: number, data: SalesOrder) {
  return request.put(`/v1/sales/orders/${id}`, data)
}

export function deleteSalesOrder(id: number) {
  return request.delete(`/v1/sales/orders/${id}`)
}

export function submitSalesOrder(id: number) {
  return request.post(`/v1/sales/orders/${id}/submit`)
}

export function approveSalesOrder(id: number) {
  return request.post(`/v1/sales/orders/${id}/approve`)
}

export function rejectSalesOrder(id: number, comment?: string) {
  return request.post(`/v1/sales/orders/${id}/reject`, { comment })
}

/** 驳回回草稿：便于重新编辑或删除 */
export function reopenSalesOrder(id: number) {
  return request.post(`/v1/sales/orders/${id}/reopen`)
}

export function closeSalesOrder(id: number) {
  return request.post(`/v1/sales/orders/${id}/close`)
}

// ---------------- 销售出库单 ----------------

export interface DeliveryItem {
  id?: number
  orderItemId?: number
  materialId?: number
  quantity?: number
  price?: number
  amount?: number
  remark?: string
}

export interface SalesDelivery {
  id?: number
  docNo?: string
  orderId?: number
  /** 来源销售订单号（后端回填，展示用） */
  orderNo?: string
  customerId?: number
  warehouseId?: number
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

export function getDelivery(id: number) {
  return request.get(`/v1/sales/deliveries/${id}`)
}

export function createDelivery(data: SalesDelivery) {
  return request.post('/v1/sales/deliveries', data)
}

export function approveDelivery(id: number) {
  return request.post(`/v1/sales/deliveries/${id}/approve`)
}

export function deleteDelivery(id: number) {
  return request.delete(`/v1/sales/deliveries/${id}`)
}
