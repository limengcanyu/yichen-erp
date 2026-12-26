import request from './request'

export interface LoginParams {
  username: string
  password: string
}

export interface LoginResult {
  token: string
  userId: string
  username: string
  realName: string
  tenantId: string
}

export function login(params: LoginParams): Promise<LoginResult> {
  return request.post('/v1/auth/login', params)
}

/** 界面偏好：三项均可只传其一 */
export interface UiPrefs {
  theme?: string
  density?: string
  radius?: string
}

export interface MeResult {
  userId: string
  username: string
  realName: string
  tenantId: string
  roleIds: string[]
  permissionCodes: string[]
  prefs?: UiPrefs
}

export function fetchMe(): Promise<MeResult> {
  return request.get('/v1/auth/me')
}

/** 保存界面偏好到当前账号（换设备后仍然生效） */
export function updatePreferences(prefs: UiPrefs): Promise<void> {
  return request.put('/v1/auth/preferences', prefs)
}

/** 修改当前账号密码 */
export interface ChangePasswordParams {
  oldPassword: string
  newPassword: string
}

export function changePassword(params: ChangePasswordParams): Promise<void> {
  return request.put('/v1/auth/password', params)
}
