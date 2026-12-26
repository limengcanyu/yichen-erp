import request from './request'

export interface OrgNode {
  id: string
  parentId?: string | null
  name: string
  code?: string | null
  sortNo?: number
  status?: string
  remark?: string | null
  children?: OrgNode[]
}

/** 组织树（children 已由服务端组装） */
export function treeOrgs() {
  return request.get('/v1/system/orgs/tree')
}

/** 扁平组织列表（下拉 / id→name 映射） */
export function allOrgs() {
  return request.get('/v1/system/orgs/all')
}

export function createOrg(data: Partial<OrgNode>) {
  return request.post('/v1/system/orgs', data)
}

export function updateOrg(id: string | number, data: Partial<OrgNode>) {
  return request.put(`/v1/system/orgs/${id}`, data)
}

export function deleteOrg(id: string | number) {
  return request.delete(`/v1/system/orgs/${id}`)
}
