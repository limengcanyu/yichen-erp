package com.yichen.common.spi;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 成本重估单的记账出口（M21-C-1）。
 *
 * <p>方向说明：inventory 是被 purchase / openapi 依赖的底层模块，不该反向依赖 finance。
 * 所以接口放 common，finance 提供实现，inventory 用 {@code ObjectProvider} 可选注入；
 * 单独跑 inventory 模块（无 finance）时降级为「只改存货不记账」，而不是启动失败。</p>
 */
public interface CostAdjustVoucherPort {

    /**
     * 为一张已生效的成本重估单记一张凭证（幂等：同 adjustId 只会生成一次）。
     *
     * @param voucher 两段差额：在手（进 1405）与已实现（进 6401），对方科目 5001
     */
    void postCostAdjust(CostAdjustVoucher voucher);

    /**
     * @param adjustId      成本重估单 id（凭证 biz_id）
     * @param docNo         重估单号 CA…（凭证 biz_no）
     * @param workOrderNo   MES 工单号
     * @param voucherDate   记账日期
     * @param stockDiff     在手差额 = (新单价 − 原入库单价) × 在手量，可正可负
     * @param realizedDiff  已实现差额 = (新单价 − 原入库单价) × 已出库数量，可正可负
     */
    record CostAdjustVoucher(Long adjustId, String docNo, String workOrderNo, LocalDate voucherDate,
                             BigDecimal stockDiff, BigDecimal realizedDiff) {
    }
}
