package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 开票登记请求（M80）。
 * <p>口径见 docs/bill-payable-design.md §5-①②：必须关联一张未结应付，票面 ≤ 未结余额。</p>
 */
@Data
public class BillPayableSaveRequest {

    private Long supplierId;
    /**
     * 供应商名（冗余存一份，凭证摘要与列表都用它）。
     * <p>finance 模块不依赖 base、读不到供应商主数据，由前端从供应商下拉带上来
     * （M79 的 {@code customerName} 同款）。</p>
     */
    private String supplierName;
    /** BANK_ACCEPT / COMMERCIAL_ACCEPT */
    private String billType;
    private String billNo;
    /** 收款人：为空时取 supplierName（§5-② V5） */
    private String payee;
    private String acceptor;

    private LocalDate issueDate;
    private LocalDate dueDate;
    private BigDecimal amount;

    /** 核销的应付单，必填（D2：不做无来源开票） */
    private Long payableId;

    private String remark;
}
