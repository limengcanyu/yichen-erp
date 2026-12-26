import request from './request'

/**
 * 序列号档案与追溯（M65）
 *
 * 档案 CRUD 走 base，追溯走 report（要 join 客户/供应商，base 不能反向依赖 sales）。
 */

export interface SerialRow {
  id?: string
  serialNo?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  /** 父批次（一期只读） */
  batchNo?: string
  productionDate?: string
  warrantyEnd?: string
  /** NONE / PENDING / PASSED / FAILED（只存不建流程） */
  inspectionStatus?: string
  /** PURCHASE / PRODUCTION / ADJUST / MANUAL */
  sourceType?: string
  sourceDocNo?: string
  /** ACTIVE 可用 / FROZEN 冻结（人为决定；在库/已售由流水派生） */
  status?: string
  /** 冻结原因（M68：冻结必填，解冻清空） */
  statusReason?: string
  /** 检验结论说明（M69：判不合格必填，会拼进冻结原因） */
  inspectionNote?: string
  /** 检验结论判定时间（M69） */
  inspectionAt?: string
  /** 状态最后变更时间（ISO 字符串） */
  statusChangedAt?: string
  remark?: string
  createdTime?: string
  /** 派生：当前在库数量（一件一桶，正常 0 或 1） */
  onHandQty?: number
  /** 派生：有量时所在的仓库 */
  warehouseId?: string
}

export interface SerialTraceEvent {
  flowId?: string
  transTime?: string
  transType?: string
  transTypeName?: string
  bizType?: string
  bizId?: string
  bizNo?: string
  warehouseId?: string
  warehouseName?: string
  quantity?: number
  costAmount?: number
  unitCost?: number
  /** 销售出库给客户名、采购入库给供应商名 */
  partnerName?: string
  remark?: string
}

export interface SerialTraceComponent {
  materialId?: string
  materialCode?: string
  materialName?: string
  batchNo?: string
  quantity?: number
}

export interface SerialTrace {
  serialNo?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  status?: string
  statusName?: string
  sourceType?: string
  sourceDocNo?: string
  firstInAt?: string
  onHand?: { warehouseId?: string; warehouseName?: string; quantity?: number }[]
  events?: SerialTraceEvent[]
  workOrderNo?: string
  workOrderComponents?: SerialTraceComponent[]
}

export interface SerialSearchRow {
  serialNo?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  docNo?: string
  transTime?: string
  quantity?: number
  customerId?: string
  customerName?: string
}

export function listSerials(params: {
  pageNum: number
  pageSize: number
  materialId?: string
  keyword?: string
  inStock?: boolean
}) {
  return request.get('/v1/base/serials', { params })
}

export function getSerial(id: string | number) {
  return request.get(`/v1/base/serials/${id}`)
}

/** 某物料在某仓还有量的序列号清单（单据行选择器用） */
export function serialOptions(materialId: string, warehouseId?: string) {
  return request.get('/v1/base/serials/options', { params: { materialId, warehouseId } })
}

export function createSerial(data: Partial<SerialRow>) {
  return request.post('/v1/base/serials', data)
}

export function updateSerial(id: string | number, data: Partial<SerialRow>) {
  return request.put(`/v1/base/serials/${id}`, data)
}

/**
 * 冻结 / 解冻（人为决定，与库存状态无关；有在库量时不能删）
 *
 * <p>M68：冻结必须给原因（进 body，不再用 query 传 status），解冻可不填；
 * 冻结后这件在销售出库、委外发料、采购退货、调拨、盘亏五条路上都会被拦。</p>
 */
export function changeSerialStatus(id: string | number, status: 'ACTIVE' | 'FROZEN', reason?: string) {
  return request.post(`/v1/base/serials/${id}/status`, { status, reason })
}

/**
 * 检验结论判定（M69）：判不合格会自动冻结该件（复用 M68 的 30006），
 * 判合格**不会**自动解冻；待检不拦出库。
 */
export function judgeInspection(id: string | number, status: 'NONE' | 'PENDING' | 'PASSED' | 'FAILED', note?: string) {
  return request.post(`/v1/base/serials/${id}/inspection`, { status, note })
}

export function deleteSerial(id: string | number) {
  return request.delete(`/v1/base/serials/${id}`)
}

/** 正查：一个序列号的完整履历（来源、时间线、在库位置、关联工单用料） */
export function getSerialTrace(serialNo: string) {
  return request.get('/v1/reports/serial/trace', { params: { serialNo } })
}

/** 反查：某客户买到过哪些序列号 */
export function serialsByCustomer(params: { customerId: string; keyword?: string; limit?: number }) {
  return request.get('/v1/reports/serial/by-customer', { params })
}

// ==================== M71 全链追溯报表（按单据 / 按物料 / 按客户） ====================

/**
 * 反查结果行：`doc*` 是「本单动作」（只有按单据查才有），`last*` 是「全局现状」。
 * 一张出库单 3 件、其中 1 件已退货时，last* 显示退货、doc* 仍显示出库——两组不能互相替代。
 */
export interface TraceRow {
  serialNo?: string
  materialId?: string
  materialCode?: string
  materialName?: string
  /** IN_STOCK / SOLD / CONSUMED / DISPOSED / SCRAPPED / UNKNOWN（派生，不落库） */
  status?: string
  statusName?: string
  inspectionStatus?: string
  onHandQty?: number
  onHandWarehouse?: string
  lastTransType?: string
  lastTransTypeName?: string
  lastTime?: string
  lastDocNo?: string
  lastWarehouse?: string
  docTransType?: string
  docTransTypeName?: string
  docQuantity?: number
  /** IN / OUT，按流水类型判断，不看数量符号 */
  docDirection?: string
  docPartnerName?: string
}

export interface TraceSummary {
  total: number
  inStock: number
  sold: number
  consumed: number
  disposed: number
  /** 派生状态 SCRAPPED（盘亏 / 其他出库 / 退供应商） */
  out: number
  unknown: number
  /** 检验结论 FAILED，与状态轴正交，不参与上面的加总 */
  failed: number
  pageSize: number
}

export interface TracePage {
  rows: TraceRow[]
  total: number
  summary: TraceSummary
}

/** 按单据号反查（不校验单据是否存在；调拨单会成对出现转出/转入两行） */
export function traceByDoc(params: {
  docNo: string
  status?: string
  inspectionStatus?: string
  pageNum?: number
  pageSize?: number
}) {
  return request.get('/v1/reports/serial/by-doc', { params })
}

/** 按物料 / 关键字反查（两者至少给一个） */
export function traceSearch(params: {
  materialId?: string
  keyword?: string
  status?: string
  inspectionStatus?: string
  pageNum?: number
  pageSize?: number
}) {
  return request.get('/v1/reports/serial/search', { params })
}
