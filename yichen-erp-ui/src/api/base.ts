import request from './request'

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

function makeApi(resource: string) {
  return {
    list: (params: { pageNum: number; pageSize: number; keyword?: string }) =>
      request.get(`/v1/base/${resource}`, { params }),
    create: (data: BaseData) => request.post(`/v1/base/${resource}`, data),
    update: (id: number, data: Partial<BaseData>) => request.put(`/v1/base/${resource}/${id}`, data),
    remove: (id: number) => request.delete(`/v1/base/${resource}/${id}`)
  }
}

export const materialApi = makeApi('materials')
export const customerApi = makeApi('customers')
export const supplierApi = makeApi('suppliers')
