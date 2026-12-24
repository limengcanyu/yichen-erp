package com.yichen.inventory.dto;

import lombok.Data;

/** 分配试算/应用请求（M59-B）：期间 + 分摊标准 */
@Data
public class OverheadAllocationRequest {
    private String period;
    /** MATERIAL / QTY / LABOR_MINUTES，空 = MATERIAL */
    private String baseType;
}
