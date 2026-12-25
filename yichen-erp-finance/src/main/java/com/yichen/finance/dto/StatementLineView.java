package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 往来对账单明细行（M83）：四类事件合成一条时间线。
 *
 * <p>{@code kind} 取值见 {@link #KIND_BIZ} / {@link #KIND_ADJUST} / {@link #KIND_SETTLE} / {@link #KIND_REVERSE}。
 * 金额一律正数，方向由 {@code debit} / {@code credit} 哪一列有值表达（设计 D4）。</p>
 */
@Data
public class StatementLineView {

    /** 单据发生（本期新增的应收/应付单）：应收在借方、应付在贷方 */
    public static final String KIND_BIZ = "BIZ";
    /** 金额冲减（退货冲原单）：应收在贷方、应付在借方 */
    public static final String KIND_ADJUST = "ADJUST";
    /** 核销（收款/付款）：应收在贷方、应付在借方 */
    public static final String KIND_SETTLE = "SETTLE";
    /** 核销作废（本期作废的、上期就已入账的核销）：把上期扣掉的加回来 */
    public static final String KIND_REVERSE = "REVERSE";

    /** 行号，从 1 开始 */
    private int seq;
    private LocalDate date;
    private String kind;
    /** 来源单据类型的原始码（BIZ/SETTLE 有值；ADJUST 取退货单类型；REVERSE 取原核销方向类型） */
    private String bizType;
    /** 中文名：由后端按 {@code VoucherBizType} 单一来源填，前端只兜底（坑 61） */
    private String bizTypeName;
    /** 账面单据号（应收 YS / 应付 YF） */
    private String docNo;
    /** 业务单据号（出库单 / 入库单 / 退货单） */
    private String bizNo;
    private LocalDate dueDate;
    private BigDecimal debit;
    private BigDecimal credit;
    /** 截至本行的滚动余额（明细被截断时，最后一行不等于 endBalance，页面要标注） */
    private BigDecimal balance;
    private String remark;
    /** 结算方式（仅 SETTLE 行有值：CASH / BANK / BILL …） */
    private String method;
}
