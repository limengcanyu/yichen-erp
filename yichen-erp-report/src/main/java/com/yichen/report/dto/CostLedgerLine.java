package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 成本明细账的一行：一笔库存流水 + 它之后的结存。
 *
 * <p>结存数量与结存金额由服务层从期初开始逐笔累加得出，**不读 {@code inv_transaction.balance_qty}**
 * （该列有三种语义，见 docs/inventory-cost-ledger-design.md §6-C2）。
 */
@Data
public class CostLedgerLine {

    private Long transId;

    /** 业务发生时间；流水未记 trans_time 时回退 created_time（§6-C10） */
    private LocalDateTime transTime;

    private String docNo;

    /** 流水类型码：PUR_IN / MES_IN / SALE_OUT / ADJUSTED ... */
    private String transType;

    /** 流水类型中文名 */
    private String transTypeName;

    private String bizType;

    /** 业务单号 */
    private String bizNo;

    /** 带符号数量：入库正、出库负、成本重估 0 */
    private BigDecimal quantity;

    /** 数量绝对值 */
    private BigDecimal absQty;

    /** IN / OUT / ADJUST */
    private String direction;

    /** 单价 = |costAmount| / |quantity|；quantity 为 0 时为 null（§6-C8） */
    private BigDecimal unitCost;

    /** 带符号金额：入库正、出库负、成本重估按差额正负 */
    private BigDecimal costAmount;

    private BigDecimal balanceQty;

    private BigDecimal balanceAmount;

    /** 结存单价 = balanceAmount / balanceQty；结存数量 0 时为 null */
    private BigDecimal balanceUnitCost;

    private String stockStatus;

    private String qualityStatus;

    private String remark;
}
