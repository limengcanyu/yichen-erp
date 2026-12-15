import request from './request'

export interface UserItem {
  id: string
  username: string
  realName?: string
  mobile?: string
  email?: string
  orgId?: string
  status: string
  remark?: string
  createdTime?: string
  updatedTime?: string
  roleIds: string[]
  roleNames: string[]
}

export interface UserQuery {
  pageNum: number
  pageSize: number
  keyword?: string
  status?: string
}

export interface UserCreatePayload {
  username: string
  password: string
  realName?: string
  mobile?: string
  email?: string
  orgId?: string | null
  remark?: string
  roleIds?: string[]
}

export interface UserUpdatePayload {
  realName?: string
  mobile?: string
  email?: string
  orgId?: string | null
  remark?: string
  roleIds?: string[]
}

export function listUsers(params: UserQuery) {
  return request.get('/v1/system/users', { params })
}

export function createUser(data: UserCreatePayload) {
  return request.post('/v1/system/users', data)
}

export function updateUser(id: string, data: UserUpdatePayload) {
  return request.put(`/v1/system/users/${id}`, data)
}

export function resetUserPassword(id: string, newPassword: string) {
  return request.put(`/v1/system/users/${id}/password`, { newPassword })
}

export function updateUserStatus(id: string, status: string) {
  return request.put(`/v1/system/users/${id}/status`, { status })
}

export function deleteUser(id: string) {
  return request.delete(`/v1/system/users/${id}`)
}
