package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 生产成本差异期末结转视图（M87）：试算、结转、反做、查询共用同一个结构。
 *
 * <p>试算时 {@code status/docNo/voucherDate} 为空、{@code lines} 是**预估**（不落库）；
 * 结转后 {@code lines} 是实际落库的明细（含重估单号与在库/已销分段）。
 */
@Data
public class CostVarianceCloseView {
    private String period;
    /** 5002 截至期末的余额：借方为正、贷方为负 */
    private BigDecimal balance;
    /** 分摊总额 = |balance| */
    private BigDecimal totalAmount;
    /** 落在在库批次的部分（改 1405） */
    private BigDecimal stockAmount;
    /** 落在已销批次的部分（进 6401） */
    private BigDecimal realizedAmount;
    private Integer candidateCount;
    /** Σ参与批次的当前成本 */
    private BigDecimal candidateCost;
    /** 余额为负（冲减）时可分摊上限 = candidateCost（每批最多减到 0.0001） */
    private BigDecimal maxClosable;
    private String status;
    private String docNo;
    private LocalDate voucherDate;
    private List<String> adjustDocNos;
    private List<CostVarianceCloseLineView> lines;
    /** 该期间是否已有一张 APPLIED 的结转单（页面上按钮的禁用依据） */
    private Boolean alreadyClosed;
    private Boolean periodClosed;
    /** M127：余额分解（账面 / 理想 / 待清理三块）；余额不可信时结转会被拒绝 */
    private CostVarianceBalanceBreakdownView balanceBreakdown;
    /** M127：这张结转单是在「余额含非差异」的情况下强制摊的 */
    private Boolean forced;
    private String forceReason;
}
