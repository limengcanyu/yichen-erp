import request from './request'

export interface OrderItem {
  id?: number
  materialId?: number
  materialCode?: string
  materialName?: string
  quantity?: number
  price?: number
  amount?: number
  receivedQty?: number
  remark?: string
}

export interface PurchaseOrder {
  id?: number
  docNo?: string
  supplierId?: number
  supplierName?: string
  orderDate?: string
  totalAmount?: number
  status?: string
  auditTime?: string
  remark?: string
  items?: OrderItem[]
}

export interface OrderPageParams {
  pageNum: number
  pageSize: number
  keyword?: string
  status?: string
}

export function listOrders(params: OrderPageParams) {
  return request.get('/v1/purchase/orders', { params })
}

export function getOrder(id: number) {
  return request.get(`/v1/purchase/orders/${id}`)
}

export function createOrder(data: PurchaseOrder) {
  return request.post('/v1/purchase/orders', data)
}

export function updateOrder(id: number, data: PurchaseOrder) {
  return request.put(`/v1/purchase/orders/${id}`, data)
}

export function deleteOrder(id: number) {
  return request.delete(`/v1/purchase/orders/${id}`)
}

export function submitOrder(id: number) {
  return request.post(`/v1/purchase/orders/${id}/submit`)
}

export function approveOrder(id: number) {
  return request.post(`/v1/purchase/orders/${id}/approve`)
}

export function rejectOrder(id: number) {
  return request.post(`/v1/purchase/orders/${id}/reject`)
}

/** 驳回回草稿：便于重新编辑或删除 */
export function reopenOrder(id: number) {
  return request.post(`/v1/purchase/orders/${id}/reopen`)
}

export function closeOrder(id: number) {
  return request.post(`/v1/purchase/orders/${id}/close`)
}

// ---------------- 采购入库单 ----------------

export interface ReceiveItem {
  id?: number
  orderItemId?: number
  materialId?: number
  quantity?: number
  price?: number
  amount?: number
  remark?: string
}

export interface PurchaseReceive {
  id?: number
  docNo?: string
  orderId?: number
  supplierId?: number
  warehouseId?: number
  receiveDate?: string
  totalQty?: number
  status?: string
  auditTime?: string
  remark?: string
  items?: ReceiveItem[]
}

export function listReceives(params: { pageNum: number; pageSize: number; keyword?: string; status?: string }) {
  return request.get('/v1/purchase/receives', { params })
}

export function getReceive(id: number) {
  return request.get(`/v1/purchase/receives/${id}`)
}

export function createReceive(data: PurchaseReceive) {
  return request.post('/v1/purchase/receives', data)
}

export function approveReceive(id: number) {
  return request.post(`/v1/purchase/receives/${id}/approve`)
}

export function deleteReceive(id: number) {
  return request.delete(`/v1/purchase/receives/${id}`)
}
