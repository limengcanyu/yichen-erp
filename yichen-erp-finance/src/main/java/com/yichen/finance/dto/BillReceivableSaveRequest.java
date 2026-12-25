package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 收票登记请求（M79）。
 * <p>口径见 docs/bill-receivable-design.md §5-①②：必须关联一张未结应收，票面 ≤ 未结余额。</p>
 */
@Data
public class BillReceivableSaveRequest {

    private Long customerId;
    /**
     * 客户名（冗余存一份，凭证摘要与列表都用它）。
     * <p>finance 模块不依赖 base、读不到客户主数据，所以由前端从客户下拉里带上来；
     * 为空时列表退化成显示 customerId（与应收页的 customerMap 兜底同口径）。</p>
     */
    private String customerName;
    /** BANK_ACCEPT / COMMERCIAL_ACCEPT */
    private String billType;
    private String billNo;
    private String drawer;
    private String acceptor;

    private LocalDate issueDate;
    private LocalDate dueDate;
    private BigDecimal amount;
    private LocalDate receivedDate;

    /** 核销的应收单，必填（D2：不做无来源收票） */
    private Long receivableId;

    private String remark;
}
