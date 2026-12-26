import request from './request'

/**
 * 采购报价单（M49）。
 *
 * 报价不是承诺：不进在途（在途 = 已审核 PO 未收 + 未转单 PR）、不碰库存、不出应付。
 * 选定供应商后 `convertQuotation` 生成**草稿**采购订单，订单自己走提交/审批。
 */

export interface PurchaseQuotationItem {
  id?: string
  materialId?: string
  quantity?: number
  /** 供应商原价 */
  price?: number
  /** 行折扣率 0~100 */
  discountRate?: number
  /** 折后单价（后端算，前端只读） */
  unitPrice?: number
  amount?: number
  /** 供应商承诺交期；空 = 转单时由订单按物料提前期推算 */
  deliveryDate?: string
  remark?: string
}

export interface PurchaseQuotation {
  id?: string
  docNo?: string
  supplierId?: string
  /** 列表回填的供应商名称（后端一次批量取，前端只读） */
  supplierName?: string
  quotationDate?: string
  /** 有效期至；空 = 长期有效 */
  validUntil?: string
  /** 账期天数，转单继承 */
  paymentDays?: number
  totalAmount?: number
  status?: string
  auditorId?: string
  auditTime?: string
  convertedOrderId?: string
  convertedOrderNo?: string
  convertedTime?: string
  /** 可选来源请购单，纯展示 */
  sourceRequisitionId?: string
  sourceRequisitionNo?: string
  /** 展示字段：是否已过期（后端按 validUntil < today 动态算） */
  expired?: boolean
  expiredDays?: number
  remark?: string
  items?: PurchaseQuotationItem[]
}

export interface PurchaseQuotationDetail {
  quotation: PurchaseQuotation
  items: PurchaseQuotationItem[]
}

/** 比价行：同一物料、不同供应商横向对比 */
export interface QuotationCompareRow {
  quotationId: string
  docNo: string
  supplierId: string
  supplierCode?: string
  supplierName?: string
  quotationDate?: string
  validUntil?: string
  expired?: boolean
  quantity?: number
  price?: number
  discountRate?: number
  unitPrice?: number
  deliveryDate?: string
  status?: string
  remark?: string
}

export function listQuotations(params: {
  pageNum: number
  pageSize: number
  keyword?: string
  status?: string
  /** 未结（排除已转单/已关闭） */
  onlyOpen?: boolean
  /** 已过期（有效期已过且未结） */
  onlyExpired?: boolean
  supplierId?: string
}) {
  return request.get('/v1/purchase/quotations', { params })
}

export function getQuotation(id: string | number) {
  return request.get(`/v1/purchase/quotations/${id}`)
}

export function createQuotation(data: PurchaseQuotation) {
  return request.post('/v1/purchase/quotations', data)
}

export function updateQuotation(id: string | number, data: PurchaseQuotation) {
  return request.put(`/v1/purchase/quotations/${id}`, data)
}

export function deleteQuotation(id: string | number) {
  return request.delete(`/v1/purchase/quotations/${id}`)
}

export function submitQuotation(id: string | number) {
  return request.post(`/v1/purchase/quotations/${id}/submit`)
}

export function approveQuotation(id: string | number) {
  return request.post(`/v1/purchase/quotations/${id}/approve`)
}

export function rejectQuotation(id: string | number, comment?: string) {
  return request.post(`/v1/purchase/quotations/${id}/reject`, { comment })
}

export function reopenQuotation(id: string | number) {
  return request.post(`/v1/purchase/quotations/${id}/reopen`)
}

export function closeQuotation(id: string | number) {
  return request.post(`/v1/purchase/quotations/${id}/close`)
}

/** 转采购订单：只允许覆盖订单日期与备注，明细全继承 */
export function convertQuotation(id: string | number, data?: { orderDate?: string; remark?: string }) {
  return request.post(`/v1/purchase/quotations/${id}/convert`, data || {})
}

/** 比价：同一物料多供应商横向对比（默认只看已批准且未过期） */
export function compareQuotations(params: {
  materialId: string
  validOnly?: boolean
  limit?: number
}) {
  return request.get('/v1/purchase/quotations/compare', { params })
}
