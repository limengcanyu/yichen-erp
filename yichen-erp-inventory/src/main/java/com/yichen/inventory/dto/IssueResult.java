package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 出库分配结果（M16-B）：一次出库可能横跨多个批次，成本必须按批分别算。
 * <p>调用方拿 {@link #totalCostAmount} 做成本结转、拿 {@link #batchNos} 做展示与追溯。
 */
@Data
public class IssueResult {

    /** 出库总量 */
    private BigDecimal totalQty = BigDecimal.ZERO;

    /** 出库总成本金额 = Σ(批数量 × 批成本) */
    private BigDecimal totalCostAmount = BigDecimal.ZERO;

    /** 逐批分配明细 */
    private List<Allocation> allocations = new ArrayList<>();

    /** 实际动到的批次（逗号串，按扣减顺序） */
    public String batchNos() {
        return allocations.stream().map(Allocation::getBatchNo).distinct()
                .reduce((a, b) -> a + "," + b).orElse("");
    }

    /** 加权平均单价（Σ金额 / Σ数量），数量为 0 时返回 0 */
    public BigDecimal averageUnitCost() {
        if (totalQty == null || totalQty.signum() == 0) {
            return BigDecimal.ZERO;
        }
        return totalCostAmount.divide(totalQty, 4, java.math.RoundingMode.HALF_UP);
    }

    /** 单个批次的扣减明细 */
    @Data
    public static class Allocation {
        private String batchNo;
        private BigDecimal qty;
        private BigDecimal unitCost;
        private BigDecimal amount;
    }
}
