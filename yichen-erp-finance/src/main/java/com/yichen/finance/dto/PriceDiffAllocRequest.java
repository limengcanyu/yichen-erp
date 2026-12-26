package com.yichen.finance.dto;

import lombok.Data;

/** 执行材料成本差异分摊（M105）：期间必填，备注可选 */
@Data
public class PriceDiffAllocRequest {
    /** yyyy-MM */
    private String period;
    private String remark;
}
