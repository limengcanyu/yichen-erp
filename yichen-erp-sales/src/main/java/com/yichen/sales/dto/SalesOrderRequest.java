package com.yichen.sales.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDate;
import java.util.List;

/**
 * 销售订单请求 DTO（含明细）
 */
@Data
public class SalesOrderRequest {
    private Long customerId;
    private LocalDate orderDate;
    /** 账期天数，留空用客户账期（M38） */
    private Integer paymentDays;
    /**
     * 签单人（sys_user.id，M84）。
     * <p>建单留空 → 取客户归属；改单留空 → <b>不修改</b>（不是清空，签单人不允许被清空）。
     */
    private Long salesmanId;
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
        /** 行交货期：空 = 取订单日期（MRP 的需求日） */
        private LocalDate deliveryDate;
        /**
         * 行税率（M145，可空）：{@code 0.1300} = 13%。不传则取物料默认税率；
         * 传了即作为本行快照，出库行继承它（同一物料卖给不同客户走不同税目是真实场景）。
         */
        private BigDecimal taxRate;
        private String remark;
    }
}
