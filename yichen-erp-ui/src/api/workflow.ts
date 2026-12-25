import request from './request'

/** 审批规则的一步（M30）：步骤名 + 该步审批角色 */
export interface ApprovalRuleStep {
  id?: number
  stepNo?: number
  stepName: string
  roleId?: number
  roleName?: string
}

/** 审批规则：单据类型 + 来源 + 金额区间 → 步骤链 */
export interface ApprovalRule {
  id?: number
  name: string
  bizType: string
  source: string
  minAmount?: number | null
  maxAmount?: number | null
  priority: number
  status?: string
  steps?: ApprovalRuleStep[]
  bizTypeName?: string
  remark?: string
}

/** 审批留痕的一条：已通过 / 已驳回 / 已作废 / 待审批 */
export interface ApprovalRecord {
  stepNo?: number
  stepName?: string
  operatorName?: string
  /** APPROVED / REJECTED / CANCELLED / PENDING */
  action?: string
  comment?: string
  time?: string
}

/** 单据的审批状态（详情页用） */
export interface ApprovalState {
  running: boolean
  /** RUNNING / APPROVED / REJECTED / CANCELLED；从未提交过审批为 null */
  status?: string | null
  ruleName?: string
  currentStep?: number
  totalSteps?: number
  amount?: number
  submitterName?: string
  rejectReason?: string
  records?: ApprovalRecord[]
}

/** 我的一条待办 */
export interface TodoTask {
  taskId: string
  bizType: string
  bizTypeName: string
  bizId: number
  docNo: string
  ruleName?: string
  currentStep?: number
  totalSteps?: number
  stepName?: string
  amount?: number
  submitterName?: string
  submitTime?: string
}

export interface RuleOptions {
  bizTypes: { value: string; label: string }[]
  sources: { value: string; label: string }[]
  roles: { value: number; label: string; code?: string }[]
}

export interface RuleQuery {
  pageNum: number
  pageSize: number
  keyword?: string
  bizType?: string
  status?: string
}

export function listRules(params: RuleQuery) {
  return request.get('/v1/workflow/rules', { params }) as unknown as Promise<any>
}

export function getRule(id: number) {
  return request.get(`/v1/workflow/rules/${id}`) as unknown as Promise<ApprovalRule>
}

export function createRule(body: ApprovalRule) {
  return request.post('/v1/workflow/rules', body) as unknown as Promise<number>
}

export function updateRule(id: number, body: ApprovalRule) {
  return request.put(`/v1/workflow/rules/${id}`, body) as unknown as Promise<void>
}

export function deleteRule(id: number) {
  return request.delete(`/v1/workflow/rules/${id}`) as unknown as Promise<void>
}

export function ruleOptions() {
  return request.get('/v1/workflow/rules/options') as unknown as Promise<RuleOptions>
}

export function myTodo(limit = 50) {
  return request.get('/v1/workflow/todo', { params: { limit } }) as unknown as Promise<TodoTask[]>
}

export function approvalState(bizType: string, bizId: number | string) {
  return request.get(`/v1/workflow/${bizType}/${bizId}/state`) as unknown as Promise<ApprovalState>
}

export function approveBiz(bizType: string, bizId: number | string, comment?: string) {
  return request.post(`/v1/workflow/${bizType}/${bizId}/approve`, { comment }) as unknown as Promise<void>
}

export function rejectBiz(bizType: string, bizId: number | string, comment: string) {
  return request.post(`/v1/workflow/${bizType}/${bizId}/reject`, { comment }) as unknown as Promise<void>
}

/** 单据类型 → 前端路由（待办箱点单号跳过去） */
export const BIZ_ROUTES: Record<string, string> = {
  PURCHASE_REQUISITION: '/purchase/requisitions',
  PURCHASE_ORDER: '/purchase/orders',
  PURCHASE_RECEIVE: '/purchase/receives',
  PURCHASE_RETURN: '/purchase/returns',
  SALES_ORDER: '/sales/orders',
  SALES_DELIVERY: '/sales/deliveries',
  SALES_RETURN: '/sales/returns',
  INV_CHECK: '/inventory/checks',
  INV_TRANSFER: '/inventory/transfers',
  INV_STATUS_TRANSFER: '/inventory/status-transfers',
  INV_SERIAL_DISPOSAL: '/inventory/disposals',
  EXPENSE_CLAIM: '/finance/expense'
}
