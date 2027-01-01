package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 坏账准备预览（M142）：只算不写，用户点「计提」前先核对四档金额、比例与差额。
 *
 * <p>口径见 {@code docs/bad-debt-provision-design.md} D1~D4：分档金额来自 {@code AgingService}（不自己算 SQL）、
 * 目标准备 = Σ(档金额 × 档比例)、按目标余额与 1231 当前余额的差额决定补提还是冲回。
 */
@Data
public class BadDebtPreviewView {

    /** 补提：diff > 0，借 6702 / 贷 1231 */
    public static final String ACTION_PROVISION = "PROVISION";
    /** 冲回：diff < 0，借 1231 / 贷 6702 */
    public static final String ACTION_RELEASE = "RELEASE";
    /** 差额不足 1 分：不出凭证 */
    public static final String ACTION_NONE = "NONE";

    private String period;
    private LocalDate asOfDate;

    private List<BadDebtBucketRow> rows = new ArrayList<>();

    /** 未结应收合计（四档之和），仅用于页面核对 */
    private BigDecimal outstandingTotal = BigDecimal.ZERO;
    /** 目标准备 */
    private BigDecimal targetAmount = BigDecimal.ZERO;
    /** 计提前 1231 贷方余额（正数） */
    private BigDecimal openingBalance = BigDecimal.ZERO;
    /** target − opening */
    private BigDecimal diffAmount = BigDecimal.ZERO;
    /** PROVISION / RELEASE / NONE */
    private String action = ACTION_NONE;

    /** 本期是否已有有效计提单（有则不能再生成，D9） */
    private boolean existingDoc;
    private String existingDocNo;
    /** 期间已关账（不能计提，D7） */
    private boolean periodClosed;
    /** 能否直接生成：无有效单 + 未关账 */
    private boolean generatable;
    /** 不能生成的原因（页面直接展示，不让用户点完再吃报错） */
    private List<String> blockers = new ArrayList<>();
    /** 口径提示（如「当前无未结应收，目标为 0，本次将冲回全部准备」） */
    private List<String> notes = new ArrayList<>();
}
