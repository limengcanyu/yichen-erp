package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 逾期到货明细行（M137）：一行订单为什么被判逾期。
 *
 * <p>字段刻意带齐「承诺交期 / 首次入库日 / 差几天」，页面不用自己再算——
 * 报表最怕的就是页面和后端各算一遍（坑 241 的同源教训）。</p>
 */
@Data
public class SupplierLateRow {

    /** 来源采购订单号 */
    private String orderDocNo;
    private String materialCode;
    private String materialName;
    /** 承诺交期（purchase_order_item.delivery_date） */
    private LocalDate dueDate;
    /** 首次入库日期；为空 = 承诺交期已过但一笔都没收 */
    private LocalDate firstReceiveDate;
    /** 逾期天数：有入库 = 首次入库日 − 交期；无入库 = 今天 − 交期 */
    private Integer daysLate;
    private BigDecimal quantity;
    private BigDecimal receivedQty;
    /** LATE 首次入库晚于交期 / PARTIAL_LATE 首批准时但至今未收齐且交期已过 */
    private String reason;
}
