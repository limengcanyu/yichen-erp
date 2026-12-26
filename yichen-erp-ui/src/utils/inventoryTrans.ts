/**
 * 库存流水 transType → 中文名。
 *
 * 这张表原先在 Stock.vue（TRANS_LABELS）与 Batch.vue（TRANS）各维护一份，
 * 结果两处都漏登记了 COST_ADJ（成本重估）与六个库存状态转移（坑 39：真机明细账
 * 会把重估行显示成原始码 COST_ADJ）。改为单一来源，新增流水类型只改这里。
 *
 * 与后端对齐的全集（yichen-erp-inventory / yichen-erp-openapi 写入处）：
 *   PUR_IN / PUR_RET / SALE_OUT / SALE_RET / OTHER_IN / OTHER_OUT
 *   CHECK_IN / CHECK_OUT / TRANSFER_IN / TRANSFER_OUT
 *   MES_IN / MES_OUT / COST_ADJ / COST_REALIZED / SERIAL_SCRAP
 *   UN_TO_QC / UN_TO_BLOCK / QC_TO_UN / QC_TO_BLOCK / BLOCK_TO_UN / BLOCK_TO_QC
 */
export const TRANS_LABELS: Record<string, string> = {
  PUR_IN: '采购入库',
  PUR_RET: '采购退货',
  SALE_OUT: '销售出库',
  SALE_RET: '销售退货',
  OTHER_IN: '其他入库',
  OTHER_OUT: '其他出库',
  CHECK_IN: '盘盈',
  CHECK_OUT: '盘亏',
  TRANSFER_IN: '调拨入库',
  TRANSFER_OUT: '调拨出库',
  MES_IN: 'MES 完工入库',
  MES_OUT: 'MES 领料出库',
  // 成本重估：quantity=0，只记金额差额（M22-B / 坑 39）
  COST_ADJ: '成本重估',
  // 已实现成本差异结转（M89）：批次已全部发出的重估差额，借 6401 / 贷 5002，
  // 1405 一分不动 —— 它不进结存，列表里要和 COST_ADJ 分开，否则看起来像「重估没生效」
  COST_REALIZED: '成本差异结转',
  // 序列号处置报废（M70）：借 6602 / 贷 1405，与盘亏同口径；单独一类才能事后分清「报废」与「手工修正减」
  SERIAL_SCRAP: '序列号报废',
  // 质量状态转移：成对 ±数量，不进总账
  UN_TO_QC: '非限制转质检',
  UN_TO_BLOCK: '非限制转冻结',
  QC_TO_UN: '质检转非限制',
  QC_TO_BLOCK: '质检转冻结',
  BLOCK_TO_UN: '冻结转非限制',
  BLOCK_TO_QC: '冻结转质检'
}

/** 兜底：查不到时原样显示编码，不隐藏数据 */
export function transLabel(transType?: string | null): string {
  if (!transType) return ''
  return TRANS_LABELS[transType] || transType
}
