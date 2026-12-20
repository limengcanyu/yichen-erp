package com.yichen.openapi.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * 销售承诺日写响应（M28）。
 *
 * <p>`lateVsRequest` 由 ERP 回算（承诺日晚于客户要求日）——两个系统各比一次口径就会分叉，
 * 而「要求日为空退回订单日期」的兜底规则本来就在 ERP 这一侧。
 */
@Data
public class SalesPromiseWriteResponse {

    /** 成功写入的行数 */
    private int accepted;

    private List<Item> items;

    @Data
    public static class Item {

        private Long itemId;

        private String orderNo;

        /** 本次写入的承诺日 */
        private LocalDate promisedDate;

        /** 客户要求日（行交期为空时取订单日期，与 open-items 口径一致） */
        private LocalDate deliveryDate;

        /** 承诺日晚于客户要求日；要求日与订单日期都为空时为 null（未知） */
        private Boolean lateVsRequest;
    }
}
