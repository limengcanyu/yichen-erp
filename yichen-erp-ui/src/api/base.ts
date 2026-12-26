import request from './request'
import { downloadExcel } from '@/utils/download'

export interface BaseData {
  /**
   * 主键。**声明成 number 只是历史包袱，运行时拿到的是字符串**：雪花 id 19 位
   * 超过 JS 安全整数（2^53），后端把 Long 统一序列化成字符串下发。
   * 任何地方 `Number(row.id)` 都会变成一个不存在的 id（M94 批量变更踩过），
   * 传后端/拼 URL 一律 `String(row.id)` 或直接用。
   *
   * <p>统一改成 `string` 会连带 7 个页面的 8 处赋值报错，留作独立改造，不在 M94 里扩散。
   */
  id?: number
  code: string
  name: string
  category?: string
  unit?: string
  spec?: string
  purchasePrice?: number
  salePrice?: number
  contact?: string
  phone?: string
  email?: string
  address?: string
  creditLimit?: number
  creditDays?: number
  creditCheck?: string
  creditOverdueDays?: number
  /** 归属业务员（M84，客户专用；其它主数据不填） */
  salesmanId?: number | string
  /** 只读展示：业务员姓名（后端回填，不落库） */
  salesmanName?: string
  status?: string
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
export const customerApi = {
  ...makeApi('customers', '客户'),
  batchUpdate: customerBatchUpdate
}

export const supplierApi = makeApi('suppliers', '供应商')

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
