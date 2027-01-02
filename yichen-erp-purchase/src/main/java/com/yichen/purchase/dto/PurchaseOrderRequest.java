package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 采购订单请求 DTO（含明细）
 */
@Data
public class PurchaseOrderRequest {
    private Long supplierId;
    private LocalDate orderDate;
    /** 账期天数，留空用供应商账期（M38） */
    private Integer paymentDays;
    private String remark;

    /**
     * 价税模式（M146，可空）：{@code INCLUSIVE} 价内（行单价含税，默认）/ {@code EXCLUSIVE} 价外（行单价不含税）。
     * <p>整张单一个口径。留空 = 含税，与全部历史单据一致；切换口径由前端换算单价、金额不变。</p>
     */
    private String taxMode;

    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private BigDecimal quantity;
        private BigDecimal price;
        /** 行交期（可空，留空按物料采购提前期推算） */
        private LocalDate deliveryDate;
        /**
         * 行税率（M144，可空）：{@code 0.1300} = 13%。不传则取物料默认税率；
         * 传了即作为本行快照，入库行继承它（同物料不同供应商税目不同是真实场景）。
         */
        private BigDecimal taxRate;
        private String remark;
    }
}
