import request from './request'

export interface OperLogItem {
  id: string
  tenantId: string
  userId?: string
  username?: string
  module: string
  action: string
  httpMethod: string
  uri: string
  handler?: string
  requestParams?: string
  resultCode?: number
  success: boolean
  errorMsg?: string
  clientIp?: string
  userAgent?: string
  durationMs?: number
  createdTime: string
}

export interface OperLogQuery {
  pageNum: number
  pageSize: number
  username?: string
  module?: string
  success?: boolean
  keyword?: string
  startTime?: string
  endTime?: string
}

export interface OperLogPage {
  records: OperLogItem[]
  total: number
  pageNum: number
  pageSize: number
}

export function listOperLogs(params: OperLogQuery): Promise<OperLogPage> {
  return request.get('/v1/system/oper-logs', { params }) as unknown as Promise<OperLogPage>
}
