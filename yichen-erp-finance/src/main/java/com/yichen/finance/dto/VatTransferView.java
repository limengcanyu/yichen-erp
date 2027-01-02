package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 增值税月末结转单视图（M149）。{@code skipped=true} 时 {@code id/docNo} 为空、只带原因。
 */
@Data
public class VatTransferView {

    private Long id;
    private String docNo;
    private String period;
    private LocalDate asOfDate;

    /** 销项净额（底稿） */
    private BigDecimal outputNet;
    /** 进项净额（底稿） */
    private BigDecimal inputNet;
    /** 应纳 = 销项 − 进项（负数留抵） */
    private BigDecimal payable;
    /** 记入 2221-06 的额度：正数贷未交、负数借留抵 */
    private BigDecimal creditAmount;

    private Long voucherId;
    private String voucherNo;
    private String status;
    private Long reversedVoucherId;
    private String reversedVoucherNo;
    private LocalDate reversedDate;
    private String remark;

    /** 本期已有有效结转单 */
    private Long existingDocId;
    private String existingDocNo;
    /** 期间已关账 */
    private boolean periodClosed;

    /** 无需结转（销项与进项都为 0） */
    private boolean skipped;
    private String reason;
}
