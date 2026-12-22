package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 现金流量表视图（直接法）。
 * <p>
 * 恒等式（见 docs/cash-flow-design.md C5）：
 * 经营净额 + 投资净额 + 筹资净额 + 未归类合计 == 期末现金 − 期初现金。
 * 不平照实返回 diff，不抛异常——正常账套不平只剩「现金科目 is_cash 被改掉」一种原因。
 */
@Data
public class CashFlowView {
    private LocalDate from;
    private LocalDate to;
    /** 恒为 3 节：经营活动 / 投资活动 / 筹资活动 */
    private List<CashFlowSection> sections;
    /** 现金及现金等价物净增加额 = 三节 net + 未归类合计 */
    private BigDecimal netIncrease;
    /** 期初现金 = voucher_date &lt; from 的现金余额 + OPENING 凭证的现金净额（C4） */
    private BigDecimal openingCash;
    /** 期末现金 = voucher_date ≤ to 的现金余额（含 OPENING） */
    private BigDecimal closingCash;
    /** diff = netIncrease − (closingCash − openingCash) */
    private BigDecimal diff;
    private Boolean balanced;
    /** 有现金流但科目未配 cash_flow_category 的（金额已计入净增加额，但没进任何项目） */
    private List<Unmapped> unmapped;
    /**
     * 间接法（净利润调节表）。与上面的直接法 sections 是同一次查询的两段结果，
     * {@code indirect.operatingNet} 必须等于 operating 节 net。见 docs/cash-flow-indirect-design.md
     */
    private CashFlowIndirect indirect;

    @Data
    public static class Unmapped {
        private String subjectCode;
        private String subjectName;
        /** 该科目分摊到的净现金流（流入正、流出负） */
        private BigDecimal amount;
    }
}
