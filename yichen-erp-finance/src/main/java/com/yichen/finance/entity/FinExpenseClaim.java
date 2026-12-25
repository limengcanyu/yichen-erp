package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 期间费用报销单（M77）：提交 → 审批 → 记账 → 付款。
 *
 * <p>两段记账：审核通过时按 {@code pay_method} 记一张（UNPAID 挂 2241；CASH/BANK 直接付现），
 * UNPAID 单的付款是第二张（{@code biz_type=EXPENSE_PAYMENT}）。口径见 docs/expense-claim-design.md。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_expense_claim")
public class FinExpenseClaim extends BaseEntity {

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_SUBMITTED = "SUBMITTED";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_PAID = "PAID";
    public static final String STATUS_REJECTED = "REJECTED";
    /** 已红冲（M78 终态）：原凭证仍 POSTED，另出反向凭证；PAID 的钱已退回，paidDate 保留 */
    public static final String STATUS_REVERSED = "REVERSED";

    public static final String PAY_UNPAID = "UNPAID";
    public static final String PAY_CASH = "CASH";
    public static final String PAY_BANK = "BANK";

    public static final String TYPE_TRAVEL = "TRAVEL";
    public static final String TYPE_OFFICE = "OFFICE";
    public static final String TYPE_ENTERTAIN = "ENTERTAIN";
    public static final String TYPE_FREIGHT = "FREIGHT";
    public static final String TYPE_OTHER = "OTHER";

    /** 报销业务日期：凭证日期取它而不是审核日（D4），否则跨月审批会把费用记到错的月份 */
    private LocalDate claimDate;
    /** 报销人 sys_user.id，可空：本期不建员工主数据（D9），姓名才是必填 */
    private Long claimantId;
    private String claimantName;
    private String deptName;
    /** TRAVEL / OFFICE / ENTERTAIN / FREIGHT / OTHER 封闭枚举 */
    private String expenseType;
    /** UNPAID / CASH / BANK 封闭枚举（D3） */
    private String payMethod;
    /** CASH→1001 / BANK→1002，UNPAID 为空；给了不匹配的科目直接拒 */
    private String cashSubjectCode;
    /** Σ 明细金额，服务端重算（D7） */
    private BigDecimal totalAmount;

    /** 审核通过时的记账凭证 */
    private Long voucherId;
    private String voucherNo;
    /** UNPAID 单付款的凭证（D5） */
    private Long payVoucherId;
    private String payVoucherNo;
    /** 付款日：CASH/BANK 直接等于 claimDate */
    private LocalDate paidDate;

    // ---------------------------------------------------------------- 红冲留痕（M78）

    /** 费用红冲凭证（借原贷方科目 / 贷各项费用明细科目） */
    private Long reverseVoucherId;
    private String reverseVoucherNo;
    /** 付款红冲凭证：只有「UNPAID 已付款」的单才有；CASH/BANK 单审核即付现，本列为空（§5-④） */
    private Long reversePayVoucherId;
    private String reversePayVoucherNo;
    /** 红冲日期 = 红冲当天，不取 claimDate（§5-②） */
    private LocalDate reversedDate;
    /** 红冲原因（必填 ≤200）：谁批准、凭什么 */
    private String reverseReason;

    /** 待付款：UNPAID 审核通过后等付款的那一段 */
    public boolean isAwaitingPayment() {
        return STATUS_APPROVED.equals(getStatus()) && PAY_UNPAID.equals(payMethod);
    }

    /** 可红冲：已审核（挂账）/ 已付款；已红冲是终态，再红冲由状态守卫拦（§5-⑤ G2） */
    public boolean isReversible() {
        return STATUS_APPROVED.equals(getStatus()) || STATUS_PAID.equals(getStatus());
    }
}
