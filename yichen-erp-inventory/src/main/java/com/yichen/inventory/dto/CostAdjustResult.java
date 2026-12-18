package com.yichen.inventory.dto;

import lombok.Builder;
import lombok.Value;

import java.math.BigDecimal;

/**
 * 成本重估的库存层结果（M22-B，M22-C-1 修正数量口径）：只描述「台账改了什么」，单据由调用方落。
 *
 * <p>金额口径是「参与调整的数量」= min(原入库数量, 当前在手量)，
 * 不是整批在手量：同一批次里可能有多张入库单，按整批重估会把别的单的成本一起改掉。
 */
@Value
@Builder
public class CostAdjustResult {
    /** 实际参与调整的数量 = min(原入库数量, 当前在手量) */
    BigDecimal revaluedQty;
    BigDecimal oldPrice;
    BigDecimal newPrice;
    BigDecimal oldAmount;
    BigDecimal newAmount;
    /** 差额 = 新金额 − 旧金额，可正可负 */
    BigDecimal diffAmount;
    /** 调整后台账均价（= 调整后整批金额 / 在手量），与单据的「目标单价」不是一回事 */
    BigDecimal stockAvgPrice;
    /** 调整流水 id */
    Long transId;
}
