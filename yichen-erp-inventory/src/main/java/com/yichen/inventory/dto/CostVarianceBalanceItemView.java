package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 5002 余额里的一段「账面与理想口径的差」（M127 设计 §4 D1，M128 按可修性分级）。
 *
 * <p>每段都必须能指到「是哪些单据造成的」和「怎么修」，否则用户看到的还是「一个数字配一句话」——
 * 与 M126 在制差异分层同一条纪律（AGENTS.md 坑 220）。
 *
 * <p><b>M128 的分级是本类最重要的字段</b>：M127 把两类性质不同的差混在一个「污染合计」里，
 * 于是闸门给出了不可执行的修法（见 {@code docs/variance-breakdown-regroup-design.md} §3）。
 * <ul>
 *   <li>{@link #SEVERITY_FIXABLE} 凭证与流水不一致 —— 5002 上凭空多出/少掉一笔没有业务对应的贷方，
 *       结转会把存货做小/做大，<b>必须先修账</b>；</li>
 *   <li>{@link #SEVERITY_ABSORBED} 两种工费估算不可比 —— 不构成存货被错记（M86 §1.3：工费在
 *       5001/5002 之间怎么摆都改不了存货合计），<b>摊掉它正是 M87 结转的本意</b>，不该拦。</li>
 * </ul>
 */
@Data
public class CostVarianceBalanceItemView {

    /** 明细编码，前端按它挂修复入口 */
    public static final String REVALUATION_VOUCHER_GAP = "REVALUATION_VOUCHER_GAP";
    /** M128：取代 M127 的 {@code RECEIPT_SPLIT_UNSPLIT} 与 {@code SPLIT_FIX}——它们是同一枚硬币的两面 */
    public static final String SPLIT_ESTIMATE_DIFF = "SPLIT_ESTIMATE_DIFF";

    /** 账错：必须先修，否则结转把错固化进存货 */
    public static final String SEVERITY_FIXABLE = "FIXABLE";
    /** 口径差：修不了也不该修，结转时一并摊掉 */
    public static final String SEVERITY_ABSORBED = "ABSORBED";

    private String code;
    private String label;
    /** 对余额的贡献（带符号）：正数让余额更借、负数让余额更贷；几段之和 == 余额 − 理想余额 */
    private BigDecimal amount;
    /** PLUS / MINUS，前端选颜色用 */
    private String sign;
    /** FIXABLE / ABSORBED：决定它拦不拦结转 */
    private String severity;
    /** 怎么修：一段能直接照做的话（ABSORBED 项写「为什么修不了」） */
    private String hint;
}
