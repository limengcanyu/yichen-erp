import request from './request'

export interface OrderItem {
  /** 已开票数量（= 该行所有入库行 invoiced_qty 之和，M12-K-B 展示字段） */
  invoicedQty?: number
  /** 价格来源（M136）：AGREEMENT / MATERIAL / MANUAL / NONE；历史行可能为空 */
  priceSource?: string
  /** 命中的供应商价格协议行 id（仅 AGREEMENT） */
  agreementId?: string
  /** 协议价快照（M136）：手工议价时也保留，供事后追溯 */
  agreementPrice?: number
  /** 仅前端：价源提示文案（协议区间 / 最近成交），不提交后端 */
  priceHint?: string
  id?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  quantity?: number
  /** 单价：提交时 null/空 = 由后端按「协议 > 物料参考进价」取价（M136），0 才是真的零元 */
  price?: number | null
  /** M146 金额口径（行快照，继承订单）：INCLUSIVE 单价含税 / EXCLUSIVE 单价不含税 */
  taxMode?: string
  /** 金额（含税总价，D3：语义与 M144 之前一致） */
  amount?: number
  /** M144 税率快照（0.13 = 13%）：提交时留空 = 后端取物料默认税率；0 = 不征税 */
  taxRate?: number | null
  /** M144 价内拆分出的不含税金额与税额（后端算，前端只展示；历史行可能为 null） */
  netAmount?: number | null
  taxAmount?: number | null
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
  id?: string
  docNo?: string
  supplierId?: string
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
  /** M146 金额口径（单据级）：INCLUSIVE 单价含税（默认）/ EXCLUSIVE 单价不含税 */
  taxMode?: string
  status?: string
  /** 来源请购单（转单生成时有值，手工单为空） */
  sourcePrId?: string
  sourcePrNo?: string
  /** 来源采购报价单（报价转单生成时有值，M49） */
  sourceQuotationId?: string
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
  orderId: string
  orderNo: string
  supplierId?: string
  supplierName?: string
  deliveryDate?: string
  alertStatus?: 'OVERDUE' | 'DUE_SOON'
  daysDiff?: number
  materialId?: string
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

export function updateOrder(id: string | number, data: PurchaseOrder) {
  return request.put(`/v1/purchase/orders/${id}`, data)
}

export function deleteOrder(id: string | number) {
  return request.delete(`/v1/purchase/orders/${id}`)
}

export function submitOrder(id: string | number) {
  return request.post(`/v1/purchase/orders/${id}/submit`)
}

export function approveOrder(id: string | number) {
  return request.post(`/v1/purchase/orders/${id}/approve`)
}

/** 驳回；走审批链时意见必填（不填后端报「驳回必须填写意见」） */
export function rejectOrder(id: string | number, comment?: string) {
  return request.post(`/v1/purchase/orders/${id}/reject`, { comment })
}

/** 驳回回草稿：便于重新编辑或删除 */
export function reopenOrder(id: string | number) {
  return request.post(`/v1/purchase/orders/${id}/reopen`)
}

export function closeOrder(id: string | number) {
  return request.post(`/v1/purchase/orders/${id}/close`)
}

// ---------------- 采购入库单 ----------------

export interface ReceiveItem {
  id?: string
  orderItemId?: string
  materialId?: string
  quantity?: number
  price?: number
  /** 金额（含税） */
  amount?: number
  /** 税率：继承订单行快照，后端回填，前端不用传（M144） */
  taxRate?: number | null
  netAmount?: number | null
  taxAmount?: number | null
  remark?: string
}

export interface PurchaseReceive {
  id?: string
  docNo?: string
  orderId?: string
  /** 来源采购订单号（后端回填，展示用） */
  orderNo?: string
  supplierId?: string
  warehouseId?: string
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

export function getReceive(id: string | number) {
  return request.get(`/v1/purchase/receives/${id}`)
}

export function createReceive(data: PurchaseReceive) {
  return request.post('/v1/purchase/receives', data)
}

export function approveReceive(id: string | number) {
  return request.post(`/v1/purchase/receives/${id}/approve`)
}

export function deleteReceive(id: string | number) {
  return request.delete(`/v1/purchase/receives/${id}`)
}

// ---------------- 采购退货单（M43） ----------------

export interface ReturnItem {
  id?: string
  /** 来源入库行（后端必填，前端只传这个 + 数量） */
  receiveItemId?: string
  receiveDocNo?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  batchNo?: string
  quantity?: number
  /** 原入库单价（服务端强制继承，前端不可改）——含税 */
  price?: number
  amount?: number
  /** 税率（继承来源入库行，后端回填，M144） */
  taxRate?: number | null
  netAmount?: number | null
  taxAmount?: number | null
  /** 入库数量 / 已退数量（展示用） */
  receivedQty?: number
  returnedQty?: number
  remark?: string
}

export interface PurchaseReturn {
  id?: string
  docNo?: string
  supplierId?: string
  supplierName?: string
  warehouseId?: string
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
  receiveItemId: string
  receiveId: string
  receiveDocNo: string
  supplierId: string
  warehouseId: string
  materialId: string
  materialCode: string
  materialName: string
  batchNo?: string
  receivedQty: number
  returnedQty: number
  returnableQty: number
  /** 原入库单价（含税） */
  price: number
  /** 原入库行税率（M144，null = 老行不征税） */
  taxRate?: number | null
  /** 序列号清单（M65，仅前端草稿态）：退几件就填几个号，保存时随 items 提交 */
  serialNos?: string
}

export function listReturns(params: {
  pageNum: number; pageSize: number; keyword?: string; status?: string; supplierId?: string
}) {
  return (request.get('/v1/purchase/returns', { params }) as unknown) as Promise<{ records: PurchaseReturn[]; total: number }>
}

export function getReturn(id: string | number) {
  return request.get(`/v1/purchase/returns/${id}`) as unknown as Promise<{ order: PurchaseReturn; items: ReturnItem[] }>
}

export function listReturnableLines(supplierId: string, keyword?: string) {
  return request.get('/v1/purchase/returns/returnable-lines', {
    params: { supplierId, keyword }
  }) as unknown as Promise<ReturnableLine[]>
}

export function createReturn(data: {
  supplierId: string; warehouseId: string; returnDate?: string; returnReason?: string
  remark?: string
  items: { receiveItemId: string; quantity: number; remark?: string; serialNos?: string }[]
}) {
  return request.post('/v1/purchase/returns', data)
}

export function approveReturn(id: string | number) {
  return request.post(`/v1/purchase/returns/${id}/approve`)
}

export function rejectReturn(id: string | number, comment?: string) {
  return request.post(`/v1/purchase/returns/${id}/reject`, { comment })
}

export function deleteReturn(id: string | number) {
  return request.delete(`/v1/purchase/returns/${id}`)
}

// ---------------- 采购申请（请购单） ----------------

export interface RequisitionItem {
  id?: string
  lineNo?: number
  materialId?: string
  quantity?: number
  price?: number
  amount?: number
  /** 需求到货日（可空）：MES 采购在途按它分档，空 = 随时可用 */
  deliveryDate?: string
  remark?: string
}

export interface PurchaseRequisition {
  id?: string
  docNo?: string
  sourceType?: string
  externalNo?: string
  requestDate?: string
  requestedBy?: number
  totalAmount?: number
  status?: string
  auditTime?: string
  convertedOrderId?: string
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

export function getRequisition(id: string | number) {
  return request.get(`/v1/purchase/requisitions/${id}`)
}

export function createRequisition(data: PurchaseRequisition) {
  return request.post('/v1/purchase/requisitions', data)
}

export function updateRequisition(id: string | number, data: PurchaseRequisition) {
  return request.put(`/v1/purchase/requisitions/${id}`, data)
}

export function deleteRequisition(id: string | number) {
  return request.delete(`/v1/purchase/requisitions/${id}`)
}

export function submitRequisition(id: string | number) {
  return request.post(`/v1/purchase/requisitions/${id}/submit`)
}

export function approveRequisition(id: string | number) {
  return request.post(`/v1/purchase/requisitions/${id}/approve`)
}

export function rejectRequisition(id: string | number, comment?: string) {
  return request.post(`/v1/purchase/requisitions/${id}/reject`, { comment })
}

export function reopenRequisition(id: string | number) {
  return request.post(`/v1/purchase/requisitions/${id}/reopen`)
}

/** 部分转单：每行可单独指定本次转多少，不传 items 表示各行剩余量全转 */
export interface ConvertLine {
  itemId: string
  quantity: number
}

export function convertRequisition(id: string | number, supplierId: string, items?: ConvertLine[]) {
  return request.post(`/v1/purchase/requisitions/${id}/convert`, { supplierId, items })
}

/** 按物料默认供应商自动转单：多供应商会拆成多张采购订单，返回订单列表；items 可选（部分转单） */
export function convertRequisitionAuto(id: string | number, items?: ConvertLine[]) {
  return request.post(`/v1/purchase/requisitions/${id}/convert-auto`, { items })
}

export function closeRequisition(id: string | number) {
  return request.post(`/v1/purchase/requisitions/${id}/close`)
}

// ---------------------------------------------------------------- 供应商价格协议（M136）

export interface SupplierPriceAgreement {
  id?: string
  docNo?: string
  supplierId?: string
  supplierName?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  price?: number
  /** 生效起始日，空 = 不限（按单据日期判，见设计 D2） */
  validFrom?: string
  /** 生效截止日，空 = 不限 */
  validTo?: string
  status?: string
  remark?: string
}

export interface SupplierPriceAgreementParams {
  pageNum: number
  pageSize: number
  keyword?: string
  supplierId?: string
  materialId?: string
  status?: string
}

export interface PurchasePriceDeal {
  date?: string
  price?: number
  quantity?: number
  supplierId?: string
  supplierName?: string
}

/** 取价结果：协议 > 物料参考进价 > 无（M136 设计 D3），最近成交只做提示（D7） */
export interface PurchasePriceQuote {
  price?: number
  /** AGREEMENT / MATERIAL / NONE */
  source?: string
  agreementId?: string
  agreementPrice?: number
  materialPrice?: number
  validFrom?: string
  validTo?: string
  lastDeals?: PurchasePriceDeal[]
  avg90d?: number
  avgFrom?: string
  avgTo?: string
}

export function listSupplierPriceAgreements(params: SupplierPriceAgreementParams) {
  return request.get('/v1/purchase/price-agreements', { params })
}

export function saveSupplierPriceAgreement(data: SupplierPriceAgreement, id?: string | number) {
  return id
    ? request.put(`/v1/purchase/price-agreements/${id}`, data)
    : request.post('/v1/purchase/price-agreements', data)
}

export function setSupplierPriceAgreementStatus(id: string | number, status: string) {
  return request.post(`/v1/purchase/price-agreements/${id}/status`, null, { params: { status } })
}

export function deleteSupplierPriceAgreement(id: string | number) {
  return request.delete(`/v1/purchase/price-agreements/${id}`)
}

/** 取价（开单/预览用）：date 传单据日期，补录上月单不会取到本月价 */
export function quotePurchasePrice(params: { supplierId?: string; materialId?: string; date?: string }) {
  return request.get('/v1/purchase/price-agreements/quote', { params })
}
