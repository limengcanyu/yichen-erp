package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 委外收货请求（M60）：一次收货可跨多个成品行，batchNo 是收回成品的批次 */
@Data
public class SubcontractReceiptRequest {

    private LocalDate receiptDate;
    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private Long itemId;
        private BigDecimal quantity;
        private String batchNo;
    }
}
