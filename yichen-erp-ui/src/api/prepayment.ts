import request from './request'

/** 预付单（M64） */
export interface Prepayment {
  id?: string
  docNo?: string
  supplierId?: string
  /** 供应商名（后端按 SPI 回填，查不到时为空，前端用 supplierMap 兜底） */
  supplierName?: string
  prepayDate?: string
  amount?: number
  /** 已冲抵（当前值）：只回答「还能冲多少」 */
  appliedAmount?: number
  method?: string
  /** 来源单据：本期只有 SUBCONTRACT（只做追溯，不约束冲抵对象） */
  bizType?: string
  bizId?: string
  bizNo?: string
  /** OPEN / PARTIAL / CLOSED / VOID */
  status?: string
  remark?: string
}

/** 一条冲抵记录（来自 fin_settlement，method=PREPAY） */
export interface PrepaymentAppliedLine {
  settlementId?: string
  payableId?: string
  payableDocNo?: string
  amount?: number
  settleDate?: string
  status?: string
  reversedDate?: string
  voucherDocNo?: string
  remark?: string
}

/** 冲抵弹窗里可选的未结应付 */
export interface PayableOption {
  id?: string
  docNo?: string
  bizType?: string
  sourceNo?: string
  amount?: number
  settledAmount?: number
  unpaidAmount?: number
}

export interface PrepaymentView {
  prepayment?: Prepayment
  unappliedAmount?: number
  appliedAmount?: number
  applied?: PrepaymentAppliedLine[]
  payables?: PayableOption[]
  voidBlockedReason?: string
}

/** 按供应商汇总的预付余额 */
export interface PrepaymentBalanceRow {
  supplierId?: string
  supplierName?: string
  totalAmount?: number
  appliedAmount?: number
  unappliedAmount?: number
  count?: number
}

export interface PrepaymentQuery {
  pageNum?: number
  pageSize?: number
  supplierId?: string
  status?: string
  keyword?: string
  from?: string
  to?: string
}

export const prepaymentApi = {
  page: (params: PrepaymentQuery) => request.get('/v1/finance/prepayments', { params }),
  detail: (id: string | number) => request.get(`/v1/finance/prepayments/${id}`),
  balance: () => request.get('/v1/finance/prepayments/balance'),
  create: (data: Partial<Prepayment>) => request.post('/v1/finance/prepayments', data),
  apply: (id: string | number, data: { payableId: string; amount: number; settleDate?: string; remark?: string }) =>
    request.post(`/v1/finance/prepayments/${id}/apply`, data),
  void: (id: string | number, remark?: string) =>
    request.post(`/v1/finance/prepayments/${id}/void`, null, { params: { remark } })
}
