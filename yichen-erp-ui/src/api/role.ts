import request from './request'

export interface Role {
  id?: string
  name: string
  code: string
  status?: string
  remark?: string
}

export interface PermissionNode {
  id: string
  parentId: string
  name: string
  code: string
  type: string
  path?: string
  sortNo?: number
  children: PermissionNode[]
}

export function listRoles(pageNum = 1, pageSize = 20) {
  return request.get('/v1/system/roles', { params: { pageNum, pageSize } })
}

/** 全部角色（用户管理页角色多选等下拉场景） */
export function listAllRoles() {
  return request.get('/v1/system/roles/all')
}

export function createRole(data: Role) {
  return request.post('/v1/system/roles', data)
}

export function updateRole(id: string | number, data: Partial<Role>) {
  return request.put(`/v1/system/roles/${id}`, data)
}

export function deleteRole(id: string | number) {
  return request.delete(`/v1/system/roles/${id}`)
}

export function getRolePermissionIds(id: string | number) {
  return request.get(`/v1/system/roles/${id}/permissionIds`)
}

export function assignRolePermissions(id: string | number, permissionIds: string[]) {
  return request.put(`/v1/system/roles/${id}/permissions`, { permissionIds })
}

export function getPermissionTree() {
  return request.get('/v1/system/permissions/tree')
}
