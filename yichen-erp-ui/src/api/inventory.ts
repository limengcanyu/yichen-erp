import request from './request'

// ---------------- 仓库 ----------------

export interface Warehouse {
  id?: number
  code?: string
  name?: string
  address?: string
  manager?: string
  phone?: string
  status?: string
}

export const warehouseApi = {
  list: (params: { pageNum: number; pageSize: number; keyword?: string }) =>
    request.get('/v1/base/warehouses', { params }),
  create: (data: Warehouse) => request.post('/v1/base/warehouses', data),
  update: (id: number, data: Partial<Warehouse>) => request.put(`/v1/base/warehouses/${id}`, data),
  remove: (id: number) => request.delete(`/v1/base/warehouses/${id}`)
}

// ---------------- 库存 ----------------

export interface InvStock {
  id?: number
  materialId?: number
  warehouseId?: number
  batchNo?: string
  quantity?: number
  lockedQty?: number
  costPrice?: number
  safetyQty?: number
}

export interface InvTransaction {
  id?: number
  materialId?: number
  warehouseId?: number
  transType?: string
  bizType?: string
  bizNo?: string
  quantity?: number
  costAmount?: number
  balanceQty?: number
  /** 质量结论（MES 完工回写）：QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED */
  qualityStatus?: string
  inspectionNo?: string
  transTime?: string
  createdTime?: string
}

export function listStocks(params: { pageNum: number; pageSize: number; materialId?: number; warehouseId?: number }) {
  return request.get('/v1/inventory/stocks', { params })
}

export function listTransactions(params: {
  pageNum: number; pageSize: number; materialId?: number; bizType?: string; transType?: string
}) {
  return request.get('/v1/inventory/transactions', { params })
}

export function adjustStock(data: {
  materialId: number; warehouseId: number; direction: 'IN' | 'OUT'; quantity: number; price?: number; remark?: string
}) {
  return request.post('/v1/inventory/stocks/adjust', data)
}

// ---------------- 安全库存预警 ----------------

export function listWarnings(params: { pageNum: number; pageSize: number; warehouseId?: number }) {
  return request.get('/v1/inventory/stocks/warning', { params })
}

export function setSafetyQty(data: { materialId: number; warehouseId: number; safetyQty: number }) {
  return request.put('/v1/inventory/stocks/safety', data)
}

// ---------------- 库存盘点 ----------------

export interface InvCheck {
  id?: number
  docNo?: string
  checkDate?: string
  warehouseId?: number
  status?: string
  totalBookQty?: number
  totalRealQty?: number
  totalDiffQty?: number
  auditTime?: string
  remark?: string
}

export function listChecks(params: { pageNum: number; pageSize: number; keyword?: string; status?: string }) {
  return request.get('/v1/inventory/checks', { params })
}

export function getCheck(id: number) {
  return request.get(`/v1/inventory/checks/${id}`)
}

export function createCheck(data: {
  warehouseId: number; checkDate?: string; remark?: string; items: { materialId: number; realQty: number }[]
}) {
  return request.post('/v1/inventory/checks', data)
}

export function approveCheck(id: number) {
  return request.post(`/v1/inventory/checks/${id}/approve`)
}

export function deleteCheck(id: number) {
  return request.delete(`/v1/inventory/checks/${id}`)
}

// ---------------- 库存调拨 ----------------

export interface InvTransfer {
  id?: number
  docNo?: string
  transferDate?: string
  fromWarehouseId?: number
  toWarehouseId?: number
  status?: string
  totalQty?: number
  auditTime?: string
  remark?: string
}

export function listTransfers(params: { pageNum: number; pageSize: number; keyword?: string; status?: string }) {
  return request.get('/v1/inventory/transfers', { params })
}

export function getTransfer(id: number) {
  return request.get(`/v1/inventory/transfers/${id}`)
}

export function createTransfer(data: {
  fromWarehouseId: number; toWarehouseId: number; transferDate?: string; remark?: string;
  items: { materialId: number; quantity: number }[]
}) {
  return request.post('/v1/inventory/transfers', data)
}

export function approveTransfer(id: number) {
  return request.post(`/v1/inventory/transfers/${id}/approve`)
}

export function deleteTransfer(id: number) {
  return request.delete(`/v1/inventory/transfers/${id}`)
}
