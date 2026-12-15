/** 统一数字展示：千分位 + 固定小数位，避免各页 toFixed 口径不一。 */
const format = (value: unknown, digits: number) => {
  const n = Number(value ?? 0)
  const safe = Number.isFinite(n) ? n : 0
  return new Intl.NumberFormat('zh-CN', {
    minimumFractionDigits: digits,
    maximumFractionDigits: digits
  }).format(safe)
}

/** 金额：两位小数（对应 DECIMAL(18,4) 的展示口径）。 */
export const money = (value: unknown) => format(value, 2)

/** 数量：两位小数。 */
export const qty = (value: unknown) => format(value, 2)

/** 单价 / 成本价：四位小数（业务精度）。 */
export const price = (value: unknown) => format(value, 4)
