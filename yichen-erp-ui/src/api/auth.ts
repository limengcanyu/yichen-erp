import request from './request'

export interface LoginParams {
  username: string
  password: string
}

export interface LoginResult {
  token: string
  userId: number
  username: string
  realName: string
  tenantId: number
}

export function login(params: LoginParams): Promise<LoginResult> {
  return request.post('/v1/auth/login', params)
}
