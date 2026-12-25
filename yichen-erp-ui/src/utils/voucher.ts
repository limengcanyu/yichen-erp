import { getVoucherBizTypes } from '@/api/finance'

/**
 * 凭证业务类型中文名字典（M74-D14）。
 *
 * <p>唯一真值在后端 {@code VoucherBizType}，通过 {@code GET /v1/finance/voucher-biz-types} 取。
 * 以前每个页面各写一份内联字典，结果 {@code VoucherList.vue} 那份只有 22 项、真机 24 种类型里
 * 5 种一直显示原始码（{@code INV_CHECK} / {@code MANUAL_ADJUST} / {@code INV_SERIAL_DISPOSAL} /
 * {@code PROD_RECEIPT} / {@code PROD_ISSUE}）——见 AGENTS.md 坑 61「重复的常量就该抽到单一来源」。</p>
 *
 * <p>用法：页面 {@code onMounted} 里先 {@code await ensureBizTypes()}，表格里同步调
 * {@code bizTypeLabel(code)}；请求失败时用 {@link FALLBACK} 兜底，不阻塞页面渲染。</p>
 */

/** 离线兜底：与后端枚举保持同序同文案，仅在字典接口失败时使用 */
const FALLBACK: Record<string, string> = {
  PURCHASE_RECEIVE: '采购入库', PURCHASE_RETURN: '采购退货',
  SALES_DELIVERY: '销售出库', SALES_RETURN: '销售退货',
  RECEIPT: '收款核销', PAYMENT: '付款核销', SETTLE_REVERSAL: '核销冲销',
  PREPAYMENT: '预付货款', PREPAYMENT_REVERSAL: '预付作废',
  PURCHASE_SUBCONTRACT_ISSUE: '委外发料', PURCHASE_SUBCONTRACT_RECEIPT: '委外收货',
  PURCHASE_SUBCONTRACT_RETURN: '委外退料',
  PERIOD_CLOSING: '期末结转', YEAR_CLOSING: '年度结转', OPENING: '期初余额', ARAP_OPENING: '期初往来',
  ASSET_ACQUISITION: '资产购置', ASSET_DEPRECIATION: '计提折旧', ASSET_DISPOSAL: '资产处置',
  OVERHEAD_COLLECT: '制造费用归集', OVERHEAD_ALLOC: '制造费用分配',
  COST_ADJUST: '成本重估', STOCK_OPENING: '库存期初',
  INV_CHECK: '盘点盈亏', MANUAL_ADJUST: '库存修正', INV_SERIAL_DISPOSAL: '序列号处置',
  INVENTORY_IMPAIRMENT: '存货跌价', PROD_RECEIPT: '生产完工', PROD_ISSUE: '生产领料',
  EXPENSE_CLAIM: '费用报销', EXPENSE_PAYMENT: '报销付款',
  EXPENSE_CLAIM_REVERSAL: '费用报销红冲', EXPENSE_PAYMENT_REVERSAL: '报销付款红冲',
  BILL_COLLECT: '票据托收', BILL_DISCOUNT: '票据贴现', BILL_DISHONOR: '票据拒付',
  BILL_ISSUE: '开立票据', BILL_PAY: '票据付款', BILL_PAYABLE_DISHONOR: '票据退票'
}

let labels: Record<string, string> = { ...FALLBACK }
let loaded = false
let pending: Promise<void> | null = null

/** 拉一次字典（多页面并发调用只发一个请求） */
export function ensureBizTypes(): Promise<void> {
  if (loaded) return Promise.resolve()
  if (pending) return pending
  pending = getVoucherBizTypes()
    .then((list: any) => {
      const map: Record<string, string> = {}
      for (const item of (list || [])) {
        if (item?.code) map[item.code] = item.name || item.code
      }
      if (Object.keys(map).length > 0) labels = { ...FALLBACK, ...map }
      loaded = true
    })
    .catch(() => {
      // 接口不可用时保留兜底字典，页面照常渲染（新增类型会显示原始码，但不至于空列）
    })
    .finally(() => { pending = null })
  return pending
}

/** 同步取中文名；未知 code 回退原码，null/空返回 '-' */
export function bizTypeLabel(code?: string | null): string {
  if (!code) return '-'
  return labels[code] || code
}

/** 下拉选项（明细账筛选凭证类型时用；未加载完返回兜底字典的顺序） */
export function bizTypeOptions(): Array<{ code: string; name: string }> {
  return Object.entries(labels).map(([code, name]) => ({ code, name }))
}
