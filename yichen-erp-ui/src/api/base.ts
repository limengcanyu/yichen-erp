import request from './request'
import { downloadExcel } from '@/utils/download'

export interface BaseData {
  /**
   * 主键。**后端把 Long 统一序列化成字符串下发**（雪花 id 19 位超过 JS 安全整数 2^53），
   * 所以类型就是 `string`，不是 number（M96 收口，此前是历史包袱 `number`）。
   * 任何 `Number(row.id)` 都会变成一个不存在的 id（M94 批量变更踩过），
   * 传后端/拼 URL 直接用。
   */
  id?: string
  code: string
  name: string
  category?: string
  unit?: string
  spec?: string
  purchasePrice?: number
  salePrice?: number
  /** 默认进项税率（M144，0.13 = 13%）：下单时若无手工税率则用它快照到订单行；空 = 不征税 */
  taxRate?: number
  contact?: string
  phone?: string
  email?: string
  address?: string
  creditLimit?: number
  creditDays?: number
  creditCheck?: string
  creditOverdueDays?: number
  /** 归属业务员（M84，客户专用；其它主数据不填） */
  salesmanId?: string
  /** 只读展示：业务员姓名（后端回填，不落库） */
  salesmanName?: string
  status?: string
  /** 暂停采购（M138）：仅采购维度冻结，档案仍可查询；与 status 正交 */
  blocked?: boolean
  /** 暂停原因：暂停时必填，恢复后为 null */
  blockReason?: string | null
  blockedAt?: string | null
  /** 只读展示：暂停操作人 id（雪花，字符串） */
  blockedBy?: string | null
  remark?: string
}

function makeApi(resource: string, label: string) {
  return {
    list: (params: { pageNum: number; pageSize: number; keyword?: string }) =>
      request.get(`/v1/base/${resource}`, { params }),
    create: (data: BaseData) => request.post(`/v1/base/${resource}`, data),
    update: (id: string | number, data: Partial<BaseData>) => request.put(`/v1/base/${resource}/${id}`, data),
    remove: (id: string | number) => request.delete(`/v1/base/${resource}/${id}`),
    /** 下载导入模板（M93）：两个 sheet，数据 sheet 只有表头 */
    importTemplate: () =>
      downloadExcel(`/v1/base/${resource}/import-template`, {}, `${label}导入模板.xlsx`),
    /**
     * Excel 导入（M93）。
     * <p>`dryRun = true` 只校验不写库。行级错误也返回 code=0，要看 `result.failed`。
     */
    importExcel: (file: File, dryRun = false) => {
      const form = new FormData()
      form.append('file', file)
      return request.post(`/v1/base/${resource}/import`, form, { params: { dryRun } })
    }
  }
}

export const materialApi = makeApi('materials', '物料')

/**
 * 客户 API = 通用 CRUD + 批量变更（M94）。
 *
 * <p>批量变更只在这里挂载，不进 `makeApi`——物料 / 供应商带上 `batchUpdate`
 * 会让 `BaseList` 的 `canBatch` 误判成「这页支持批量」，只是拿不到 `batchPerm` 才没露出来，
 * 属于埋雷。这里挂载后 `props.api.batchUpdate` 才存在，客户页的多选列与按钮才会渲染。
 */
/**
 * 客户 API = 通用 CRUD + 批量变更 + 准入开关（M139）。
 *
 * <p>四个动作共用一个权限码 `base:customer:delivery`：能暂停发货就能恢复，
 * 不出现「点得下去但恢复不了」的半开权限（与 M138 供应商同一取舍）。
 */
export const customerApi = {
  ...makeApi('customers', '客户'),
  batchUpdate: customerBatchUpdate,
  /** 暂停发货：原因必填（后端 1~200 字），暂停后不能新建销售单据，也不能审核出库 */
  block: (id: string | number, reason: string) =>
    request.post(`/v1/base/customers/${id}/block`, { reason }),
  /** 恢复发货：清空暂停标记、原因、时间与操作人 */
  unblock: (id: string | number) => request.post(`/v1/base/customers/${id}/unblock`),
  /** 停用档案：整档停用，之后不能用于销售单据与出库（错误码 30009） */
  disable: (id: string | number) => request.post(`/v1/base/customers/${id}/disable`),
  /** 启用档案：只取消停用，不影响「暂停发货」标记 */
  enable: (id: string | number) => request.post(`/v1/base/customers/${id}/enable`)
}

/**
 * 供应商 API = 通用 CRUD + 准入开关（M138）。
 *
 * <p>四个动作共用一个权限码 `base:supplier:status`：能停用就能恢复，
 * 不出现「点得下去但恢复不了」的半开权限。
 */
export const supplierApi = {
  ...makeApi('suppliers', '供应商'),
  /** 暂停采购：原因必填（后端 1~200 字校验），暂停后不能新建任何采购单据 */
  block: (id: string | number, reason: string) =>
    request.post(`/v1/base/suppliers/${id}/block`, { reason }),
  /** 恢复采购：清空暂停标记、原因、时间与操作人 */
  unblock: (id: string | number) => request.post(`/v1/base/suppliers/${id}/unblock`),
  /** 停用档案：整档停用，之后不能用于采购单据（错误码 30007） */
  disable: (id: string | number) => request.post(`/v1/base/suppliers/${id}/disable`),
  /** 启用档案：只取消停用，不影响「暂停采购」标记 */
  enable: (id: string | number) => request.post(`/v1/base/suppliers/${id}/enable`)
}

/** 批量变更结果（M94，与后端 CustomerBatchUpdateResult 同构） */
export interface BatchUpdateResult {
  requested: number
  updated: number
  unchanged: number
}

/**
 * 客户档案批量变更（M94）：选中多行改<b>一个</b>字段。
 *
 * <p>`value` 一律传字符串：业务员 id 是 19 位雪花，超过 JS 安全整数，
 * 按 number 传会变成一个不存在的人（M84 踩过）。服务端按 `field` 解析并校验。
 *
 * <p>不放进 `makeApi`：批量变更只有客户有，物料 / 供应商带上这个方法只会误导。
 */
export async function customerBatchUpdate(
  ids: string[],
  field: string,
  value: string
): Promise<BatchUpdateResult> {
  const result = await request.post('/v1/base/customers/batch-update', { ids, field, value })
  return result as unknown as BatchUpdateResult
}


/** 导入结果（与后端 ImportResult 同构；一条错误 = 行号 + 列名（整行级为空）+ 原因） */
export interface ImportErrorRow {
  rowNum: number
  column?: string | null
  message: string
}

export interface ImportResult {
  total: number
  created: number
  willCreate: number
  failed: number
  dryRun: boolean
  totalErrors: number
  errorsTruncated: boolean
  errors: ImportErrorRow[]
  ignoredColumns: string[]
}
