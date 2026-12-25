package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 对账单附带的「期末未结清单」一行（M83，设计 D7）：客户最关心的不是欠多少，是哪几笔、哪笔逾期。
 */
@Data
public class StatementOpenItemView {

    /** 账面单据号（应收 YS / 应付 YF） */
    private String docNo;
    /** 业务类型原码，中文名走 VoucherBizType 单一来源 */
    private String bizType;
    private String bizTypeName;
    /** 业务单号（出库单 / 入库单 / 期初往来 …） */
    private String bizNo;
    private LocalDate bizDate;
    private LocalDate dueDate;
    /** 原金额 */
    private BigDecimal amount;
    /** 已核销（按时点重放，不是当前 settled_amount） */
    private BigDecimal settled;
    /** 未结 = amount − settled（只列 > 0 的） */
    private BigDecimal outstanding;
    /** 逾期天数（to − dueDate，未逾期为 0） */
    private int overdueDays;
    /** 账龄分档：0-30 / 31-60 / 61-90 / 90+（边界含上界，与 AgeBucket 一致） */
    private String bucket;
}
