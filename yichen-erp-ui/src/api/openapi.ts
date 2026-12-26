import request from './request'

export interface OpenApp {
  id?: string
  name?: string
  appKey?: string
  scopes?: string[]
  status?: 'ENABLED' | 'DISABLED'
  lastAccessTime?: string
  createdTime?: string
  remark?: string
}

export interface OpenAppSecret {
  id: string
  name: string
  appKey: string
  appSecret: string
  scopes: string[]
  status: string
}

export const OPEN_SCOPES = [
  { value: 'base:read', label: '基础资料', desc: '物料 / 客户 / 供应商 / 仓库' },
  { value: 'inventory:read', label: '库存', desc: '库存台账与安全库存' },
  { value: 'purchase:read', label: '采购订单', desc: '采购订单头信息' },
  { value: 'sales:read', label: '销售订单', desc: '销售订单头信息' },
  { value: 'inventory:write', label: '库存写操作', desc: '完工入库 / 领料出库（需幂等键）' },
  { value: 'purchase:write', label: '采购写操作', desc: 'MES 净需求推送请购单（需幂等键）' },
  { value: 'sales:write', label: '销售写操作', desc: 'MES 交期承诺回写承诺日（需幂等键）' }
]

export function listOpenApps() {
  return request.get('/v1/openapi/apps')
}

export function createOpenApp(data: { name: string; scopes: string[]; remark?: string }) {
  return request.post('/v1/openapi/apps', data)
}

export function resetOpenAppSecret(id: string | number) {
  return request.post(`/v1/openapi/apps/${id}/reset-secret`)
}

export function enableOpenApp(id: string | number) {
  return request.post(`/v1/openapi/apps/${id}/enable`)
}

export function disableOpenApp(id: string | number) {
  return request.post(`/v1/openapi/apps/${id}/disable`)
}
