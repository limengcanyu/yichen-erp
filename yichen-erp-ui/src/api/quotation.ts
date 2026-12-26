import request from './request'

/**
 * 销售报价单（M48）。
 *
 * 报价不是合同：不占信用额度、不进 MRP 待交行、不碰库存。客户确认后 `convertQuotation`
 * 生成**草稿**销售订单，订单自己走提交/审批。
 */

export interface QuotationItem {
  id?: string
  materialId?: string
  quantity?: number
  /** 标准单价（报价原价） */
  price?: number
  /** 行折扣率 0~100 */
  discountRate?: number
  /** 折后单价（后端算，前端只读） */
  unitPrice?: number
  amount?: number
  deliveryDate?: string
  remark?: string
}

export interface SalesQuotation {
  id?: string
  docNo?: string
  customerId?: string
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
  /** 展示字段：是否已过期（后端按 validUntil < today 动态算） */
  expired?: boolean
  expiredDays?: number
  remark?: string
  items?: QuotationItem[]
}

export interface QuotationDetail {
  quotation: SalesQuotation
  items: QuotationItem[]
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
  customerId?: string
}) {
  return request.get('/v1/sales/quotations', { params })
}

export function getQuotation(id: string | number) {
  return request.get(`/v1/sales/quotations/${id}`)
}

export function createQuotation(data: SalesQuotation) {
  return request.post('/v1/sales/quotations', data)
}

export function updateQuotation(id: string | number, data: SalesQuotation) {
  return request.put(`/v1/sales/quotations/${id}`, data)
}

export function deleteQuotation(id: string | number) {
  return request.delete(`/v1/sales/quotations/${id}`)
}

export function submitQuotation(id: string | number) {
  return request.post(`/v1/sales/quotations/${id}/submit`)
}

export function approveQuotation(id: string | number) {
  return request.post(`/v1/sales/quotations/${id}/approve`)
}

export function rejectQuotation(id: string | number, comment?: string) {
  return request.post(`/v1/sales/quotations/${id}/reject`, { comment })
}

export function reopenQuotation(id: string | number) {
  return request.post(`/v1/sales/quotations/${id}/reopen`)
}

export function closeQuotation(id: string | number) {
  return request.post(`/v1/sales/quotations/${id}/close`)
}

/** 转销售订单：只允许覆盖订单日期与备注，明细全继承 */
export function convertQuotation(id: string | number, data?: { orderDate?: string; remark?: string }) {
  return request.post(`/v1/sales/quotations/${id}/convert`, data || {})
}
