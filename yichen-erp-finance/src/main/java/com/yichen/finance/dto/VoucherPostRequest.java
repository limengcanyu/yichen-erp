package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 自动记账请求：由采购入库/销售出库审核时组装
 */
@Data
public class VoucherPostRequest {
    private String bizType;
    private Long bizId;
    private String bizNo;
    private LocalDate voucherDate;
    private List<Line> lines;
    private String remark;

    @Data
    public static class Line {
        private String summary;
        private String subjectCode;
        private BigDecimal debitAmount;
        private BigDecimal creditAmount;
    }
}
