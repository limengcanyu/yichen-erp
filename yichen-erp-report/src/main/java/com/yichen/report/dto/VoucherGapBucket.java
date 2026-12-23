package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 单据级缺口的分档汇总（M57）。
 *
 * <p>由<b>全量</b>数据算出，不受明细分页截断影响；两侧金额都给出来，
 * 让人一眼看到「库存多少 / 总账多少 / 差多少」，而不是只给一个差额（同 M55 坑 80）。
 */
@Data
public class VoucherGapBucket {

    private String status;
    private String statusName;
    private long docCount;

    /** 库存流水金额合计 */
    private BigDecimal invAmount;
    /** 凭证金额合计（只算 POSTED） */
    private BigDecimal glAmount;
    /** 总账 − 库存 */
    private BigDecimal diff;
}
