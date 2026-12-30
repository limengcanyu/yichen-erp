package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 重估未配对的一笔（流水侧或凭证侧），供页面逐笔核对（M126）。
 *
 * <p>{@link #bulk} 是「灌库痕迹」的判定结果，不是写死日期：同一天、同一分钟内出现 ≥20 笔未配对的同侧记录，
 * 就是一次性灌库造出来的（真机 12-24 09:34 那一批），金额再大也不是当前业务产生的错账。
 */
@Data
public class ProductionCostRevalPairRow {

    /** 流水侧是 {@code inv_transaction.biz_no}（工单/领料号），凭证侧是成本调整单号 {@code CA*} */
    private String bizNo;
    /** 带符号金额：流水侧 = {@code cost_amount}，凭证侧 = 5002 的「贷 − 借」 */
    private BigDecimal amount = BigDecimal.ZERO;
    /** 流水侧 = {@code trans_time} 的日期，凭证侧 = {@code voucher_date} */
    private LocalDate bizDate;
    /** 一分钟内同侧 ≥20 笔：属一次性灌库数据，不是当前业务错账 */
    private boolean bulk;
}
