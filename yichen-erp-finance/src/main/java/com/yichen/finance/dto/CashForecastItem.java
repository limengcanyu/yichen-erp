package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 资金计划的一笔明细（M143）：一张未结往来或一张未动作票据。 */
@Data
public class CashForecastItem {

    /** AR 未结应收 / AP 未结应付 / BR 应收票据 / BP 应付票据 */
    private String type;
    /** 单据号：应收/应付走 doc_no，票据走 doc_no */
    private String docNo;
    /** 往来单位：客户或供应商名称 */
    private String partyName;
    /** 到期日；为空表示这笔无法排期 */
    private LocalDate dueDate;
    /** 未结金额（应收/应付 = amount − settled_amount；票据 = amount） */
    private BigDecimal amount = BigDecimal.ZERO;
    /** 所属桶键 */
    private String bucketKey;
    /** IN 流入 / OUT 流出 */
    private String direction;
    /** 已逾期天数，未逾期为 0（页面排序用，接口不再二次计算） */
    private long overdueDays;
}
