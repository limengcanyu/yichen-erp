package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 坏账准备计提单（M142）的列表 / 详情视图。
 *
 * <p>四档金额与比例是<b>落库快照</b>：账龄随时间滚动，事后打开历史单据看到的必须是当时的数。
 */
@Data
public class BadDebtDocView {

    private Long id;
    private String docNo;
    private String period;
    private LocalDate asOfDate;
    private String status;

    private List<BadDebtBucketRow> rows = new ArrayList<>();

    private BigDecimal outstandingTotal = BigDecimal.ZERO;
    private BigDecimal targetAmount = BigDecimal.ZERO;
    private BigDecimal openingBalance = BigDecimal.ZERO;
    private BigDecimal diffAmount = BigDecimal.ZERO;
    /** PROVISION 补提 / RELEASE 冲回 / NONE 未出凭证 */
    private String action;

    private Long voucherId;
    private String voucherNo;
    private Long reversedVoucherId;
    private String reversedVoucherNo;
    private LocalDate reversedDate;

    private String remark;
    private Long createdBy;
    private LocalDateTime createdTime;
}
