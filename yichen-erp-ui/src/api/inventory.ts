import request from './request'

// ---------------- 仓库 ----------------

export interface Warehouse {
  id?: string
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
  update: (id: string | number, data: Partial<Warehouse>) => request.put(`/v1/base/warehouses/${id}`, data),
  remove: (id: string | number) => request.delete(`/v1/base/warehouses/${id}`)
}

// ---------------- 库存 ----------------

export interface InvStock {
  id?: string
  materialId?: string
  warehouseId?: string
  batchNo?: string
  /** 非限制使用库存（可用量，SAP LABST） */
  quantity?: number
  /** 质检库存（SAP INSME），不参与可用量 */
  qcQty?: number
  /** 冻结库存（SAP SPEME），不参与可用量 */
  blockedQty?: number
  lockedQty?: number
  costPrice?: number
  safetyQty?: number
}

export interface InvTransaction {
  id?: string
  materialId?: string
  warehouseId?: string
  transType?: string
  bizType?: string
  bizNo?: string
  quantity?: number
  costAmount?: number
  balanceQty?: number
  /** 质量结论（MES 完工回写）：QUALIFIED / CONCESSION / UNQUALIFIED / UNINSPECTED */
  qualityStatus?: string
  inspectionNo?: string
  /** 本笔变动落入的库存状态：UNRESTRICTED / QC / BLOCKED */
  stockStatus?: string
  transTime?: string
  createdTime?: string
}

export function listStocks(params: {
  pageNum: number; pageSize: number; materialId?: string; warehouseId?: string; stockStatus?: string
  batchNo?: string
}) {
  return request.get('/v1/inventory/stocks', { params })
}

export function listTransactions(params: {
  pageNum: number; pageSize: number; materialId?: string; bizType?: string; transType?: string
}) {
  return request.get('/v1/inventory/transactions', { params })
}

export function adjustStock(data: {
  materialId: string; warehouseId: string; direction: 'IN' | 'OUT'; quantity: number; price?: number; remark?: string
}) {
  return request.post('/v1/inventory/stocks/adjust', data)
}

// ---------------- 安全库存预警 ----------------

export function listWarnings(params: { pageNum: number; pageSize: number; warehouseId?: string }) {
  return request.get('/v1/inventory/stocks/warning', { params })
}

export function setSafetyQty(data: { materialId: string; warehouseId: string; safetyQty: number }) {
  return request.put('/v1/inventory/stocks/safety', data)
}

// ---------------- 库存盘点 ----------------

export interface InvCheck {
  id?: string
  docNo?: string
  checkDate?: string
  warehouseId?: string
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

export function getCheck(id: string | number) {
  return request.get(`/v1/inventory/checks/${id}`)
}

export function createCheck(data: {
  warehouseId: string; checkDate?: string; remark?: string; items: { materialId: string; realQty: number }[]
}) {
  return request.post('/v1/inventory/checks', data)
}

export function approveCheck(id: string | number) {
  return request.post(`/v1/inventory/checks/${id}/approve`)
}

export function deleteCheck(id: string | number) {
  return request.delete(`/v1/inventory/checks/${id}`)
}

// ---------------- 库存调拨 ----------------

export interface InvTransfer {
  id?: string
  docNo?: string
  transferDate?: string
  fromWarehouseId?: string
  toWarehouseId?: string
  status?: string
  totalQty?: number
  auditTime?: string
  remark?: string
}

export function listTransfers(params: { pageNum: number; pageSize: number; keyword?: string; status?: string }) {
  return request.get('/v1/inventory/transfers', { params })
}

export function getTransfer(id: string | number) {
  return request.get(`/v1/inventory/transfers/${id}`)
}

export function createTransfer(data: {
  fromWarehouseId: string; toWarehouseId: string; transferDate?: string; remark?: string;
  items: { materialId: string; quantity: number }[]
}) {
  return request.post('/v1/inventory/transfers', data)
}

export function approveTransfer(id: string | number) {
  return request.post(`/v1/inventory/transfers/${id}/approve`)
}

export function deleteTransfer(id: string | number) {
  return request.delete(`/v1/inventory/transfers/${id}`)
}

// ---------------- 库存状态转移（M14） ----------------

export interface InvStatusTransfer {
  id?: string
  docNo?: string
  status?: string
  fromStatus?: string
  toStatus?: string
  auditorId?: string
  auditTime?: string
  createdTime?: string
  remark?: string
}

export interface InvStatusTransferItem {
  id?: string
  transferId?: string
  lineNo?: number
  materialId?: string
  warehouseId?: string
  quantity?: number
  materialCode?: string
  materialName?: string
  warehouseName?: string
  /** 源状态当前数量（服务端回填，不落库） */
  sourceQty?: number
}

export function listStockTransfers(params: {
  pageNum: number; pageSize: number; keyword?: string; status?: string; fromStatus?: string; toStatus?: string
}) {
  return request.get('/v1/inventory/stock-transfers', { params })
}

export function getStockTransfer(id: string | number) {
  return request.get(`/v1/inventory/stock-transfers/${id}`)
}

export function createStockTransfer(data: {
  fromStatus: string; toStatus: string; remark?: string;
  items: { materialId: string; warehouseId: string; quantity: number }[]
}) {
  return request.post('/v1/inventory/stock-transfers', data)
}

export function approveStockTransfer(id: string | number) {
  return request.post(`/v1/inventory/stock-transfers/${id}/approve`)
}

export function deleteStockTransfer(id: string | number) {
  return request.delete(`/v1/inventory/stock-transfers/${id}`)
}

/** 产成品成本重估单（M22-B）：由 MES 成本补齐后自动生成，管理端只读 */
export function listCostAdjusts(params: {
  pageNum: number; pageSize: number; workOrderNo?: string; docNo?: string; status?: string
}) {
  return request.get('/v1/inventory/cost-adjusts', { params })
}

/** 主键按字符串透传（19 位雪花超 JS 安全整数，见 docs/snowflake-id-precision-design.md） */
export function getCostAdjust(id: string | number) {
  return request.get(`/v1/inventory/cost-adjusts/${id}`)
}

// ---------------- 库存期初单（M54） ----------------

export interface StockOpeningLine {
  materialId?: string
  materialCode?: string
  materialName?: string
  warehouseId?: string
  warehouseName?: string
  batchNo?: string
  quantity?: number
  price?: number
  amount?: number
}

export interface StockOpeningView {
  exists: boolean
  period?: string
  openingDate?: string
  lineCount?: number
  totalQty?: number
  totalAmount?: number
  /** 期初日期之后已有的其他业务流水笔数（>0 时不允许重建） */
  laterTxCount?: number
  /** 期初凭证里 1403 + 1405 的借方净额 */
  glStockAmount?: number
  /** totalAmount − glStockAmount，只提示不阻止 */
  difference?: number
  lines: StockOpeningLine[]
}

export function getStockOpening() {
  return request.get('/v1/inventory/stocks/opening')
}

export function saveStockOpening(data: {
  period: string
  lines: {
    materialId: string
    warehouseId: string
    batchNo?: string
    quantity: number
    price?: number
  }[]
}) {
  return request.post('/v1/inventory/stocks/opening', data)
}

// ---------------- 序列号处置单（M70） ----------------

export interface InvSerialDisposal {
  id?: string
  docNo?: string
  /** SCRAP 报废 / CONCEDE 让步接收 */
  disposalType?: string
  warehouseId?: string
  reason?: string
  status?: string
  remark?: string
  auditorId?: string
  auditTime?: string
  createdTime?: string
}

export interface InvSerialDisposalItem {
  id?: string
  disposalId?: string
  materialId?: string
  serialId?: string
  serialNo?: string
  /** 审核时回填：报废出库流水的成本（让步接收为空） */
  costAmount?: number
  remark?: string
}

export interface SerialDisposalCandidate {
  serialId?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  serialNo?: string
  status?: string
  statusReason?: string
  inspectionNote?: string
  inspectionAt?: string
  warehouseId?: string
  warehouseName?: string
  onHandQty?: number
}

export function listSerialDisposals(params: {
  pageNum: number; pageSize: number; keyword?: string; status?: string; disposalType?: string
}) {
  return request.get('/v1/inventory/serial-disposals', { params })
}

export function getSerialDisposal(id: string | number) {
  return request.get(`/v1/inventory/serial-disposals/${id}`)
}

/** 可处置的不合格件：检验结论 FAILED、在库、未被在途处置单占用 */
export function listDisposalCandidates(params: { materialId?: string; warehouseId?: string; keyword?: string }) {
  return request.get('/v1/inventory/serial-disposals/failed-serials', { params })
}

export function createSerialDisposal(data: {
  disposalType: string
  warehouseId: string
  reason: string
  remark?: string
  items: { serialId: string; remark?: string }[]
}) {
  return request.post('/v1/inventory/serial-disposals', data)
}

export function updateSerialDisposal(id: string | number, data: {
  disposalType: string
  warehouseId: string
  reason: string
  remark?: string
  items: { serialId: string; remark?: string }[]
}) {
  return request.put(`/v1/inventory/serial-disposals/${id}`, data)
}

export function approveSerialDisposal(id: string | number) {
  return request.post(`/v1/inventory/serial-disposals/${id}/approve`)
}

export function rejectSerialDisposal(id: string | number, comment?: string) {
  return request.post(`/v1/inventory/serial-disposals/${id}/reject`, { comment })
}

export function deleteSerialDisposal(id: string | number) {
  return request.delete(`/v1/inventory/serial-disposals/${id}`)
}
