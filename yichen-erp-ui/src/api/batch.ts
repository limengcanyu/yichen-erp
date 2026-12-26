import request from './request'

/**
 * 批次档案（M16-C）
 *
 * 列表与追溯走 inventory（带跨仓结存、效期状态），档案增删改走 base。
 * 分两个资源是因为结存量属于库存，base 不能反向依赖 inventory。
 */

export interface BatchRow {
  id?: string
  docNo?: string
  batchNo?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  unit?: string
  supplierBatchNo?: string
  productionDate?: string
  expiryDate?: string
  shelfLifeDays?: number
  inspectionStatus?: string
  /** ACTIVE 可用 / FROZEN 冻结 / EXPIRED 已过期（由失效日期实时计算） */
  status?: string
  sourceType?: string
  sourceDocNo?: string
  remark?: string
  /** 剩余有效天数：无效期为空，已过期为负数 */
  remainingDays?: number | null
  expired?: boolean
  nearExpiry?: boolean
  qty?: number
  qcQty?: number
  blockedQty?: number
  costAmount?: number
  hasStock?: boolean
}

export interface BatchTraceLine {
  transTime?: string
  transType?: string
  bizType?: string
  bizNo?: string
  warehouseId?: string
  qty?: number
  absQty?: number
  unitCost?: number
  amount?: number
  qualityStatus?: string
  stockStatus?: string
  remark?: string
}

export interface BatchTrace {
  batchId?: string
  batchNo?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  unit?: string
  productionDate?: string
  expiryDate?: string
  supplierBatchNo?: string
  status?: string
  inspectionStatus?: string
  sourceType?: string
  sourceDocNo?: string
  balanceQty?: number
  inbound: BatchTraceLine[]
  outbound: BatchTraceLine[]
}

export function listBatches(params: {
  pageNum: number; pageSize: number; keyword?: string; materialId?: string
  expiryStatus?: string; status?: string
}) {
  return request.get('/v1/inventory/batches', { params })
}

export function getBatchTrace(id: string | number) {
  return request.get(`/v1/inventory/batches/${id}/trace`)
}

export function createBatch(data: Partial<BatchRow>) {
  return request.post('/v1/base/batches', data)
}

export function updateBatch(id: string | number, data: Partial<BatchRow>) {
  return request.put(`/v1/base/batches/${id}`, data)
}

/** 冻结 / 解冻：冻结后指定该批次出库会被拒绝 */
export function changeBatchStatus(id: string | number, status: 'ACTIVE' | 'FROZEN') {
  return request.post(`/v1/base/batches/${id}/status`, { status })
}

export function removeBatch(id: string | number) {
  return request.delete(`/v1/base/batches/${id}`)
}
