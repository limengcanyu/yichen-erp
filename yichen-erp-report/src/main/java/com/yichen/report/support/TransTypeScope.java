package com.yichen.report.support;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 库存流水的「记账口径」唯一出处（M56，见 {@code docs/inventory-booked-scope-design.md}）。
 *
 * <p><b>四桶</b>，不是三桶也不是两桶（M89 加第四桶）：
 * <ul>
 *   <li>{@link #BOOKED} —— 已记账，总账（1403/1405）有对应凭证；</li>
 *   <li>{@link #NEUTRAL} —— <b>不记账</b>：同一物料上成对出现、一正一负、净额恒为 0。
 *       仓库之间搬货（调拨）、质量状态换桶（状态转移）都不改变存货总额，SAP 的 311/312、321/322
 *       同样不产生 FI 凭证；</li>
 *   <li>{@link #FIN_ONLY} —— <b>只进损益、不动存货</b>：有 FI 凭证，但凭证里没有 1405/1403 分录。
 *       代表是「批次已全部发出」的成本重估差额（借 6401 / 贷 5002）。它<b>不进结存</b>——
 *       台账侧压根没有这笔金额的载体，把它算成存货会让三本账永远差这一截（M89 真机 752.1369）；</li>
 *   <li>{@link #UNBOOKED} —— 应记而未记，<b>包括尚未登记的新类型</b>。</li>
 * </ul>
 *
 * <p><b>未登记类型绝不默认中性</b>：默认「不记账」会把真的漏账静默藏起来，默认「未记账」只是让报表难看。
 *
 * <p>SQL 白名单之所以是字面量常量（而不是由 List 拼出来）：{@code @Select} 的值必须是编译期常量，
 * 由方法调用的结果拼出来的字符串编译不过。为保持「只有一份数据」，两张 List 与中文名都由字面量反解得到。
 */
public final class TransTypeScope {

    public static final String BOOKED = "BOOKED";
    public static final String NEUTRAL = "NEUTRAL";
    /** 只进损益、不动存货（M89）。有凭证，但凭证不含 1405/1403 */
    public static final String FIN_ONLY = "FIN_ONLY";
    public static final String UNBOOKED = "UNBOOKED";

    /** 已记账类型的 SQL 字面量（唯一来源，{@link #BOOKED_TYPES} 由它反解） */
    public static final String BOOKED_SQL = "'PUR_IN','PUR_RET','SALE_OUT','SALE_RET','COST_ADJ',"
            + "'MES_IN','MES_OUT','CHECK_IN','CHECK_OUT','OTHER_IN','OTHER_OUT',"
            + "'SUBCON_OUT','SUBCON_IN','SUBCON_RET','SERIAL_SCRAP'";

    /** 不记账（中性）类型的 SQL 字面量：调拨一对 + 六种状态转移 */
    public static final String NEUTRAL_SQL = "'TRANSFER_IN','TRANSFER_OUT',"
            + "'UN_TO_QC','UN_TO_BLOCK','QC_TO_UN','QC_TO_BLOCK','BLOCK_TO_UN','BLOCK_TO_QC'";

    /**
     * 只进损益类型的 SQL 字面量（M89）。
     *
     * <p>所有回放的带符号金额表达式必须对它返回 0（{@code InventoryCostMapper.SIGNED_AMOUNT} 等
     * 三份副本，见设计 §6.1），否则它会同时污染估值表、明细账、台账核对与跌价准备。
     */
    public static final String FIN_ONLY_SQL = "'COST_REALIZED'";

    /**
     * 「消耗类」出库的 SQL 字面量（M72 库龄报表判「最后动销日」用，见 {@code docs/stock-aging-design.md} D15）。
     *
     * <p><b>调拨与状态转移刻意不在内</b>：把货从一个仓搬到另一个仓、从非限制挪到质检，都不是需求发生。
     * 把它们算成动销，呆滞料会被「内部搬仓」洗白——这是库龄报表最容易被写错的地方。</p>
     */
    public static final String CONSUME_SQL = "'SALE_OUT','MES_OUT','SUBCON_OUT',"
            + "'PUR_RET','PUR_RETURN','SERIAL_SCRAP','CHECK_OUT','OTHER_OUT'";

    public static final List<String> BOOKED_TYPES = split(BOOKED_SQL);
    public static final List<String> CONSUME_TYPES = split(CONSUME_SQL);
    public static final List<String> NEUTRAL_TYPES = split(NEUTRAL_SQL);
    public static final List<String> FIN_ONLY_TYPES = split(FIN_ONLY_SQL);

    /**
     * 全部已登记类型的中文名（明细账 / 估值行 / 自检三个出口共用一份）。
     *
     * <p>新增移动类型时**必须同时**在这里加中文名，否则明细账会显示原始码（AGENTS.md 坑 39）。
     */
    private static final Map<String, String> LABELS = new LinkedHashMap<>();

    static {
        LABELS.put("PUR_IN", "采购入库");
        LABELS.put("PUR_RET", "采购退货");
        LABELS.put("PUR_RETURN", "采购退货");
        LABELS.put("SALE_OUT", "销售出库");
        LABELS.put("SALE_RET", "销售退货");
        LABELS.put("COST_ADJ", "成本重估");
        // 成本重估的真实写入值是 COST_ADJ（InvCostAdjustService），ADJUSTED 只是历史笔误，两个都要认
        LABELS.put("ADJUSTED", "成本重估");
        // 「批次已全部发出」的成本重估差额（M89）：只进损益、不动存货，与 COST_ADJ 必须分开
        LABELS.put("COST_REALIZED", "成本差异结转");
        LABELS.put("MES_IN", "完工入库");
        LABELS.put("MES_OUT", "领料出库");
        LABELS.put("MES_ISSUE", "领料出库");
        LABELS.put("CHECK_IN", "盘盈");
        LABELS.put("CHECK_OUT", "盘亏");
        LABELS.put("OTHER_IN", "库存修正增");
        LABELS.put("OTHER_OUT", "库存修正减");
        LABELS.put("SUBCON_OUT", "委外发料");
        LABELS.put("SUBCON_IN", "委外收货");
        LABELS.put("SUBCON_RET", "委外退料");
        // 序列号处置报废（M70）：借 6602 / 贷 1405，与盘亏同口径
        LABELS.put("SERIAL_SCRAP", "序列号报废");
        LABELS.put("OPENING_IN", "期初入库");
        LABELS.put("TRANSFER_IN", "调拨入库");
        LABELS.put("TRANSFER_OUT", "调拨出库");
        LABELS.put("UN_TO_QC", "非限制转质检");
        LABELS.put("QC_TO_UN", "质检转非限制");
        LABELS.put("UN_TO_BLOCK", "非限制转冻结");
        LABELS.put("BLOCK_TO_UN", "冻结转非限制");
        LABELS.put("QC_TO_BLOCK", "质检转冻结");
        LABELS.put("BLOCK_TO_QC", "冻结转质检");
    }

    private TransTypeScope() {
    }

    /** 记账口径；未登记一律 {@link #UNBOOKED} */
    public static String scopeOf(String transType) {
        if (transType == null) {
            return UNBOOKED;
        }
        if (BOOKED_TYPES.contains(transType)) {
            return BOOKED;
        }
        if (NEUTRAL_TYPES.contains(transType)) {
            return NEUTRAL;
        }
        if (FIN_ONLY_TYPES.contains(transType)) {
            return FIN_ONLY;
        }
        return UNBOOKED;
    }

    /** 是否已登记过口径（自检用来点出「新类型忘了登记」） */
    public static boolean registered(String transType) {
        return transType != null
                && (BOOKED_TYPES.contains(transType) || NEUTRAL_TYPES.contains(transType)
                || FIN_ONLY_TYPES.contains(transType));
    }

    /**
     * 该类型是否影响存货结存（M89）。
     *
     * <p>SQL 侧由三份 {@code SIGNED_AMOUNT} 副本各自判，Java 侧（明细账逐行金额）用这个方法，
     * 保证「估值表 / 台账核对 / 跌价准备 / 明细账」四处口径一致。
     */
    public static boolean affectsStock(String transType) {
        return !FIN_ONLY_TYPES.contains(transType);
    }

    /** 是否「消耗类」出库（动销口径，见 {@link #CONSUME_SQL}） */
    public static boolean isConsume(String transType) {
        return transType != null && CONSUME_TYPES.contains(transType);
    }

    /** 中文名；未登记返回 null，由调用方决定回落成原码 */
    public static String labelOf(String transType) {
        return transType == null ? null : LABELS.get(transType);
    }

    private static List<String> split(String sqlLiteral) {
        return List.of(sqlLiteral.replace("'", "").split(","));
    }
}
