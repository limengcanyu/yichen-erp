package com.yichen.inventory.dto;

import lombok.Builder;
import lombok.Value;

import java.math.BigDecimal;

/**
 * 成本重估的库存层结果（M22-B）：只描述「台账改了什么」，单据由调用方落。
 * 金额都是「在手量」口径，不是原入库量。
 */
@Value
@Builder
public class CostAdjustResult {
    /** 重估时的在手量（三状态合计） */
    BigDecimal revaluedQty;
    BigDecimal oldPrice;
    BigDecimal newPrice;
    BigDecimal oldAmount;
    BigDecimal newAmount;
    /** 差额 = 新金额 − 旧金额，可正可负 */
    BigDecimal diffAmount;
    /** 调整流水 id */
    Long transId;
}
