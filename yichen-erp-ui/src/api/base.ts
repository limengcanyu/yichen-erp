import request from './request'
import { downloadExcel } from '@/utils/download'

export interface BaseData {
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
    update: (id: number, data: Partial<BaseData>) => request.put(`/v1/base/${resource}/${id}`, data),
    remove: (id: number) => request.delete(`/v1/base/${resource}/${id}`),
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
export const customerApi = makeApi('customers', '客户')
export const supplierApi = makeApi('suppliers', '供应商')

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
