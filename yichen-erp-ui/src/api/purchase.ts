import request from './request'

export interface OrderItem {
  /** 已开票数量（= 该行所有入库行 invoiced_qty 之和，M12-K-B 展示字段） */
  invoicedQty?: number
  id?: number
  materialId?: number
  materialCode?: string
  materialName?: string
  quantity?: number
  price?: number
  amount?: number
  receivedQty?: number
  remark?: string
  deliveryDate?: string
}

export interface PurchaseOrder {
  /** 已入库金额（本单所有入库应付合计） */
  receivedAmount?: number
  /** 已开票金额 */
  invoicedAmount?: number
  /** NOT_INVOICED / PARTIAL / INVOICED */
  invoiceStatus?: string
  id?: number
  docNo?: string
  supplierId?: number
  supplierName?: string
  orderDate?: string
  /** 账期天数，覆盖供应商默认；null = 用供应商账期（M38） */
  paymentDays?: number
  /** 头级交期（明细最早） */
  deliveryDate?: string
  /** 逾期天数（列表展示字段） */
  overdueDays?: number
  /** 未收数量合计（列表展示字段） */
  openQty?: number
  totalAmount?: number
  status?: string
  /** 来源请购单（转单生成时有值，手工单为空） */
  sourcePrId?: number
  sourcePrNo?: string
  /** 来源采购报价单（报价转单生成时有值，M49） */
  sourceQuotationId?: number
  sourceQuotationNo?: string
  auditTime?: string
  remark?: string
  items?: OrderItem[]
}

export interface OrderPageParams {
  pageNum: number
  pageSize: number
  keyword?: string
  deliveryStatus?: string
  status?: string
  sourcePrNo?: string
  invoiceStatus?: string
}

/** 到货提醒（工作台/催货清单）：逾期 + N 日内到期，行级 */
export interface DeliveryAlert {
  orderId: number
  orderNo: string
  supplierId?: number
  supplierName?: string
  deliveryDate?: string
  alertStatus?: 'OVERDUE' | 'DUE_SOON'
  daysDiff?: number
  materialId?: number
  materialCode?: string
  materialName?: string
  quantity?: number
  receivedQty?: number
  openQty?: number
}

export function listDeliveryAlerts(days = 7) {
  return request.get('/v1/purchase/orders/delivery-alerts', { params: { days } })
}

export function listOrders(params: OrderPageParams) {
  return request.get('/v1/purchase/orders', { params })
}

export function getOrder(id: string | number) {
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

/** 驳回；走审批链时意见必填（不填后端报「驳回必须填写意见」） */
export function rejectOrder(id: number, comment?: string) {
  return request.post(`/v1/purchase/orders/${id}/reject`, { comment })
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
  /** 来源采购订单号（后端回填，展示用） */
  orderNo?: string
  supplierId?: number
  warehouseId?: number
  receiveDate?: string
  totalQty?: number
  status?: string
  auditTime?: string
  remark?: string
  items?: ReceiveItem[]
}

export function listReceives(params: { pageNum: number; pageSize: number; keyword?: string; status?: string; orderNo?: string }) {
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

// ---------------- 采购退货单（M43） ----------------

export interface ReturnItem {
  id?: number
  /** 来源入库行（后端必填，前端只传这个 + 数量） */
  receiveItemId?: number
  receiveDocNo?: string
  materialId?: number
  materialCode?: string
  materialName?: string
  batchNo?: string
  quantity?: number
  /** 原入库单价（服务端强制继承，前端不可改） */
  price?: number
  amount?: number
  /** 入库数量 / 已退数量（展示用） */
  receivedQty?: number
  returnedQty?: number
  remark?: string
}

export interface PurchaseReturn {
  id?: number
  docNo?: string
  supplierId?: number
  supplierName?: string
  warehouseId?: number
  warehouseName?: string
  returnDate?: string
  /** QUALITY / OVER_DELIVERY / WRONG_ITEM / PRICE / OTHER */
  returnReason?: string
  totalQty?: number
  totalAmount?: number
  status?: string
  auditTime?: string
  rejectReason?: string
  /** 来源入库单号，逗号拼接（后端回填，展示用） */
  receiveDocNos?: string
  remark?: string
  items?: ReturnItem[]
}

/** 可退入库行：只回「已审核 + 可退 > 0」的行，前端不自己算可退 */
export interface ReturnableLine {
  receiveItemId: number
  receiveId: number
  receiveDocNo: string
  supplierId: number
  warehouseId: number
  materialId: number
  materialCode: string
  materialName: string
  batchNo?: string
  receivedQty: number
  returnedQty: number
  returnableQty: number
  price: number
  /** 序列号清单（M65，仅前端草稿态）：退几件就填几个号，保存时随 items 提交 */
  serialNos?: string
}

export function listReturns(params: {
  pageNum: number; pageSize: number; keyword?: string; status?: string; supplierId?: number
}) {
  return (request.get('/v1/purchase/returns', { params }) as unknown) as Promise<{ records: PurchaseReturn[]; total: number }>
}

export function getReturn(id: number) {
  return request.get(`/v1/purchase/returns/${id}`) as unknown as Promise<{ order: PurchaseReturn; items: ReturnItem[] }>
}

export function listReturnableLines(supplierId: number, keyword?: string) {
  return request.get('/v1/purchase/returns/returnable-lines', {
    params: { supplierId, keyword }
  }) as unknown as Promise<ReturnableLine[]>
}

export function createReturn(data: {
  supplierId: number; warehouseId: number; returnDate?: string; returnReason?: string
  remark?: string
  items: { receiveItemId: number; quantity: number; remark?: string; serialNos?: string }[]
}) {
  return request.post('/v1/purchase/returns', data)
}

export function approveReturn(id: number) {
  return request.post(`/v1/purchase/returns/${id}/approve`)
}

export function rejectReturn(id: number, comment?: string) {
  return request.post(`/v1/purchase/returns/${id}/reject`, { comment })
}

export function deleteReturn(id: number) {
  return request.delete(`/v1/purchase/returns/${id}`)
}

// ---------------- 采购申请（请购单） ----------------

export interface RequisitionItem {
  id?: number
  lineNo?: number
  materialId?: number
  quantity?: number
  price?: number
  amount?: number
  /** 需求到货日（可空）：MES 采购在途按它分档，空 = 随时可用 */
  deliveryDate?: string
  remark?: string
}

export interface PurchaseRequisition {
  id?: number
  docNo?: string
  sourceType?: string
  externalNo?: string
  requestDate?: string
  requestedBy?: number
  totalAmount?: number
  status?: string
  auditTime?: string
  convertedOrderId?: number
  convertedOrderNo?: string
  /** 拆单后的全部采购订单号（逗号分隔），convertedOrderNo 是首张 */
  convertedOrderNos?: string
  convertTime?: string
  /** 明细里最早的需求到货日（后端回填，不落库） */
  earliestDeliveryDate?: string
  remark?: string
  items?: RequisitionItem[]
}

export interface RequisitionPageParams {
  pageNum: number
  pageSize: number
  keyword?: string
  status?: string
  sourceType?: string
  /** 交期区间（按明细 delivery_date 过滤，ISO 日期） */
  deliveryFrom?: string
  deliveryTo?: string
  /** true = 只看没有交期的单（这些单在 MRP 里只能按「随时可用」算在途） */
  noDelivery?: boolean
}

export function listRequisitions(params: RequisitionPageParams) {
  return request.get('/v1/purchase/requisitions', { params })
}

export function getRequisition(id: number) {
  return request.get(`/v1/purchase/requisitions/${id}`)
}

export function createRequisition(data: PurchaseRequisition) {
  return request.post('/v1/purchase/requisitions', data)
}

export function updateRequisition(id: number, data: PurchaseRequisition) {
  return request.put(`/v1/purchase/requisitions/${id}`, data)
}

export function deleteRequisition(id: number) {
  return request.delete(`/v1/purchase/requisitions/${id}`)
}

export function submitRequisition(id: number) {
  return request.post(`/v1/purchase/requisitions/${id}/submit`)
}

export function approveRequisition(id: number) {
  return request.post(`/v1/purchase/requisitions/${id}/approve`)
}

export function rejectRequisition(id: number, comment?: string) {
  return request.post(`/v1/purchase/requisitions/${id}/reject`, { comment })
}

export function reopenRequisition(id: number) {
  return request.post(`/v1/purchase/requisitions/${id}/reopen`)
}

/** 部分转单：每行可单独指定本次转多少，不传 items 表示各行剩余量全转 */
export interface ConvertLine {
  itemId: number
  quantity: number
}

export function convertRequisition(id: number, supplierId: number, items?: ConvertLine[]) {
  return request.post(`/v1/purchase/requisitions/${id}/convert`, { supplierId, items })
}

/** 按物料默认供应商自动转单：多供应商会拆成多张采购订单，返回订单列表；items 可选（部分转单） */
export function convertRequisitionAuto(id: number, items?: ConvertLine[]) {
  return request.post(`/v1/purchase/requisitions/${id}/convert-auto`, { items })
}

export function closeRequisition(id: number) {
  return request.post(`/v1/purchase/requisitions/${id}/close`)
}
