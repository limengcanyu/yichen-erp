package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 收款批建单请求（M102）。
 *
 * <p>一个批只能有一个客户、一种收款方式、一个收款日（设计 D1）。
 * {@code amount} 为空时按当前未结额全收（排程页默认就是这个值）。
 */
@Data
public class ReceiptRunSaveRequest {
    private Long customerId;
    private String method;
    private LocalDate receiptDate;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long receivableId;
        /** 本次收款额（≤ 未结额）；为空 = 全额 */
        private BigDecimal amount;
    }
}
