package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 付款批建单请求（M101）。
 *
 * <p>一个批只能有一个供应商、一种结算方式、一个付款日（设计 D1）。
 * {@code amount} 为空时按当前未结额全额付（排程页默认就是这个值）。
 */
@Data
public class PaymentRunSaveRequest {
    private Long supplierId;
    private String method;
    private LocalDate payDate;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long payableId;
        /** 本次付款额（≤ 未结额）；为空 = 全额 */
        private BigDecimal amount;
    }
}
