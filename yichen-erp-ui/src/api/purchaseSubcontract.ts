import request from './request'

/** 委外加工单成品行（M60） */
export interface SubcontractItem {
  /** 前端展开态用的稳定键（不提交给后端） */
  _k?: string
  id?: string
  lineNo?: number
  materialId?: string
  materialCode?: string
  materialName?: string
  /** 成品数量 */
  quantity?: number
  /** 加工费单价 */
  unitPrice?: number
  /** 已收货数量 */
  receivedQty?: number
  /** 未收数量（后端算） */
  pendingQty?: number
  /** 已发料金额（本行组件合计） */
  issuedComponentAmount?: number
  /** 已随收货转出的组件成本 */
  receivedComponentAmount?: number
  remark?: string
  components?: SubcontractComponent[]
}

/** 组件行 */
export interface SubcontractComponent {
  id?: string
  itemId?: string
  lineNo?: number
  materialId?: string
  materialCode?: string
  materialName?: string
  /** 单位用量 */
  qtyPerUnit?: number
  /** 应发数量 = 单位用量 × 成品数量 */
  requiredQty?: number
  /** 已发料数量 */
  issuedQty?: number
  /** 已退料数量 */
  returnedQty?: number
  /** 还可发 */
  pendingQty?: number
  /** 可退数量 = 已发 − 已退 − 已耗用 */
  returnableQty?: number
  /** 已发料金额 */
  issuedAmount?: number
  remark?: string
}

/** 发料/收货/退料 单据（子单） */
export interface SubcontractDoc {
  id?: string
  docType?: 'ISSUE' | 'RECEIPT' | 'RETURN'
  docNo?: string
  bizDate?: string
  amount?: number
  voucherNo?: string
  lines?: SubcontractDocLine[]
}

export interface SubcontractDocLine {
  materialCode?: string
  materialName?: string
  batchNo?: string
  quantity?: number
  amount?: number
  unitCost?: number
}

export interface Subcontract {
  id?: string
  docNo?: string
  supplierId?: string
  supplierName?: string
  warehouseId?: string
  warehouseName?: string
  subcontractDate?: string
  status?: string
  totalProcessingAmount?: number
  rejectReason?: string
  auditTime?: string
  remark?: string
  /** 列表摘要：首行成品「编码 名称 × 数量」，多行带「等 N 项」 */
  itemSummary?: string
}

export interface SubcontractDetail extends Subcontract {
  items?: SubcontractItem[]
  issues?: SubcontractDoc[]
  receipts?: SubcontractDoc[]
  returns?: SubcontractDoc[]
  orderedQty?: number
  receivedQty?: number
  issuedAmount?: number
  /** 还在供应商处的料（1408 余额口径） */
  outsideMaterialAmount?: number
  accruedProcessingAmount?: number
  settledProcessingAmount?: number
  /** 已开票（M63，与结算页同算法） */
  invoicedProcessingAmount?: number
  uninvoicedProcessingAmount?: number
  unpaidProcessingAmount?: number
  earliestDueDate?: string
  overdueDays?: number | null
  payableNos?: string
  canEdit?: boolean
  canSubmit?: boolean
  canAudit?: boolean
  canIssue?: boolean
  canReceive?: boolean
  canClose?: boolean
  closeNotice?: string
}

export interface SubcontractPageParams {
  pageNum: number
  pageSize: number
  keyword?: string
  status?: string
  supplierId?: string
}

export interface SubcontractSaveRequest {
  supplierId?: string
  warehouseId?: string
  subcontractDate?: string
  remark?: string
  items: SubcontractItem[]
}

export interface SubcontractIssueRequest {
  issueDate?: string
  lines: { componentId: string; quantity: number; batchNo?: string }[]
}

export interface SubcontractReceiptRequest {
  receiptDate?: string
  lines: { itemId: string; quantity: number; batchNo?: string }[]
}

export interface SubcontractReturnRequest {
  returnDate?: string
  lines: { componentId: string; quantity: number; batchNo?: string }[]
}

export function listSubcontracts(params: SubcontractPageParams) {
  return request.get('/v1/purchase/subcontracts', { params })
}

export function getSubcontract(id: string | number) {
  return request.get<SubcontractDetail>(`/v1/purchase/subcontracts/${id}`)
}

export function createSubcontract(data: SubcontractSaveRequest) {
  return request.post<number>('/v1/purchase/subcontracts', data)
}

export function updateSubcontract(id: string | number, data: SubcontractSaveRequest) {
  return request.put(`/v1/purchase/subcontracts/${id}`, data)
}

export function deleteSubcontract(id: string | number) {
  return request.delete(`/v1/purchase/subcontracts/${id}`)
}

export function submitSubcontract(id: string | number) {
  return request.post(`/v1/purchase/subcontracts/${id}/submit`)
}

export function approveSubcontract(id: string | number) {
  return request.post(`/v1/purchase/subcontracts/${id}/approve`)
}

export function rejectSubcontract(id: string | number, comment?: string) {
  return request.post(`/v1/purchase/subcontracts/${id}/reject`, { comment })
}

export function closeSubcontract(id: string | number) {
  return request.post<SubcontractDetail>(`/v1/purchase/subcontracts/${id}/close`)
}

export function issueComponents(id: string | number, data: SubcontractIssueRequest) {
  return request.post<SubcontractDetail>(`/v1/purchase/subcontracts/${id}/issues`, data)
}

export function receiveProducts(id: string | number, data: SubcontractReceiptRequest) {
  return request.post<SubcontractDetail>(`/v1/purchase/subcontracts/${id}/receipts`, data)
}

export function returnComponents(id: string | number, data: SubcontractReturnRequest) {
  return request.post<SubcontractDetail>(`/v1/purchase/subcontracts/${id}/returns`, data)
}
