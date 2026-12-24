package com.yichen.report.support;

import java.math.BigDecimal;

/**
 * 序列号状态派生的<b>唯一口径</b>（M71 D3）。
 *
 * <p>状态不落库，按「在库量 &gt; 0 → 在库；否则看最后一条流水」派生（与 M65 正查同一套规则，
 * 坑 63 的同一条原则：当前状态字段没有历史，就不要拿它当历史）。</p>
 *
 * <p><b>为什么 Java 与 SQL 各写一份</b>：报表要 SQL 分页（`total` / `OFFSET` / `LIMIT` 都在库里算），
 * 状态又必须能作为筛选条件进 WHERE，投影不可能全搬到 Java。所以本文件里
 * {@link #derive} 与 {@link #STATUS_CASE_SQL} 并排放、逐分支一一对应，
 * 由 `SerialTraceReportTest.statusConsistentWithTrace` 交叉断言两边永远同结论——
 * 改一处忘了另一处，那个用例当场红。</p>
 *
 * <p><b>码值不要改名</b>：`SCRAPPED` 已出现在 M65 正查响应与 M67 开放接口契约里，
 * 它的语义是「已出库（盘亏 / 其他出库 / 退供应商）」，与 M70 档案终态 `SCRAPPED`（已报废）撞名。
 * 改名会破坏外部契约；正确做法是前端按维度各写限定文案（D14）。</p>
 */
public final class SerialStatusDeriver {

    public static final String IN_STOCK = "IN_STOCK";
    public static final String SOLD = "SOLD";
    public static final String CONSUMED = "CONSUMED";
    public static final String DISPOSED = "DISPOSED";
    public static final String SCRAPPED = "SCRAPPED";
    public static final String UNKNOWN = "UNKNOWN";

    /**
     * 状态表达式（SQL 侧），依赖外部查询提供的两个别名：
     * {@code st.qty}（该 (物料, 号) 的在库量合计，无行时为 NULL）与 {@code lt.*}（最后一条流水）。
     *
     * <p>会被拼进 {@code <script>}，所以 {@code >} 必须写成 {@code &gt;}（`InventoryCostMapper` 的教训）。
     */
    public static final String STATUS_CASE_SQL =
            "CASE WHEN COALESCE(st.qty, 0) &gt; 0 THEN '" + IN_STOCK + "' "
                    + "WHEN lt.serial_no IS NULL THEN '" + UNKNOWN + "' "
                    + "WHEN lt.trans_type = 'SALE_OUT' THEN '" + SOLD + "' "
                    + "WHEN lt.trans_type IN ('MES_OUT','PROD_ISSUE','SUBCON_OUT') THEN '" + CONSUMED + "' "
                    + "WHEN lt.trans_type = 'SERIAL_SCRAP' THEN '" + DISPOSED + "' "
                    + "WHEN lt.trans_type IN ('CHECK_OUT','OTHER_OUT','PUR_RET') THEN '" + SCRAPPED + "' "
                    + "ELSE '" + UNKNOWN + "' END";

    /** 出库类流水（判方向用）；其余一律视为入库方向 */
    private static final java.util.Set<String> INBOUND = java.util.Set.of(
            "PUR_IN", "PUR_RETURN", "SALE_RET", "CHECK_IN", "OTHER_IN",
            "TRANSFER_IN", "MES_IN", "PROD_RECEIPT", "SUBCON_IN", "OPENING_IN");

    private SerialStatusDeriver() {
    }

    /** 与 {@link #STATUS_CASE_SQL} 逐分支对应的 Java 实现 */
    public static String derive(BigDecimal onHandQty, String lastTransType) {
        if (onHandQty != null && onHandQty.signum() > 0) {
            return IN_STOCK;
        }
        if (lastTransType == null) {
            return UNKNOWN;
        }
        if ("SALE_OUT".equals(lastTransType)) {
            return SOLD;
        }
        if (isIssue(lastTransType)) {
            return CONSUMED;
        }
        if ("SERIAL_SCRAP".equals(lastTransType)) {
            return DISPOSED;
        }
        if ("CHECK_OUT".equals(lastTransType) || "OTHER_OUT".equals(lastTransType)
                || "PUR_RET".equals(lastTransType)) {
            return SCRAPPED;
        }
        return UNKNOWN;
    }

    /**
     * 状态中文名。`SCRAPPED` 在追溯维度读作「已出库」——它的三种来源是盘亏、其他出库、退供应商，
     * 都不是报废（报废是 `DISPOSED`）。前端另有更完整的限定文案，这里给的是通用短名。
     */
    public static String nameOf(String status) {
        if (status == null) {
            return null;
        }
        switch (status) {
            case IN_STOCK:
                return "在库";
            case SOLD:
                return "已售出";
            case CONSUMED:
                return "已投料";
            case DISPOSED:
                return "已报废";
            case SCRAPPED:
                return "已出库";
            default:
                return "未知（无在库量也无出库记录）";
        }
    }

    /** 生产领料类：这三类都表示「装到产品上去了」 */
    public static boolean isIssue(String transType) {
        return "MES_OUT".equals(transType) || "PROD_ISSUE".equals(transType)
                || "SUBCON_OUT".equals(transType);
    }

    /** 生产入库类 */
    public static boolean isProduction(String transType) {
        return "MES_IN".equals(transType) || "PROD_RECEIPT".equals(transType)
                || "SUBCON_IN".equals(transType);
    }

    /**
     * 流水方向。<b>按类型白名单判断，不看 {@code quantity} 的符号</b>（D15 末段）：
     * 各写入方对符号的约定并不齐，M41/M60 出过「带符号金额再传方向、方向被翻两次」的事故（坑 44）。
     * 符号只用于记账金额，不用于表达方向。
     */
    public static String directionOf(String transType) {
        return INBOUND.contains(transType) ? "IN" : "OUT";
    }
}
