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
  totalAmount?: number
  status?: string
  auditTime?: string
  remark?: string
  latestPromiseDate?: string
  promiseLateCount?: number
  items?: SalesItem[]
}

export function listSalesOrders(params: { pageNum: number; pageSize: number; keyword?: string; status?: string }) {
  return request.get('/v1/sales/orders', { params })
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

export function rejectSalesOrder(id: number) {
  return request.post(`/v1/sales/orders/${id}/reject`)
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
