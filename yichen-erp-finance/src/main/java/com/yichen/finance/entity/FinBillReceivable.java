package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 应收票据（M79）：收票登记即记账并核销应收，之后托收 / 贴现 / 背书 / 拒付四种动作。
 *
 * <p>口径见 docs/bill-receivable-design.md：
 * <ul>
 *   <li>收票 = 借 1121 应收票据 / 贷 1122 应收账款，必须关联一张未结应收（D2）</li>
 *   <li>四个动作都从 {@link #STATUS_RECEIVED} 出发，且都是终态，没有任何反做（D7）</li>
 *   <li>不提供删除：收票即记账，凭证生成后单据不能消失（D6）</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_bill_receivable")
public class FinBillReceivable extends BaseEntity {

    /** 在库：已登记、已核销应收，等待托收 / 贴现 / 背书 / 拒付 */
    public static final String STATUS_RECEIVED = "RECEIVED";
    /** 已托收（借 1002 / 贷 1121） */
    public static final String STATUS_COLLECTED = "COLLECTED";
    /** 已贴现（借 1002 实收 + 借 6604 贴现息 / 贷 1121 票面） */
    public static final String STATUS_DISCOUNTED = "DISCOUNTED";
    /** 已背书（借 2202 / 贷 1121，同时核销一张应付） */
    public static final String STATUS_ENDORSED = "ENDORSED";
    /** 已拒付 / 退票（借 1122 / 贷 1121，并新开一张 BILL_DISHONOR 应收） */
    public static final String STATUS_DISHONORED = "DISHONORED";

    public static final String TYPE_BANK_ACCEPT = "BANK_ACCEPT";
    public static final String TYPE_COMMERCIAL_ACCEPT = "COMMERCIAL_ACCEPT";

    private Long customerId;
    /** 冗余客户名：列表与凭证摘要都读它，避免每次 join 主数据（坑 58 的一次回填） */
    private String customerName;

    /** BANK_ACCEPT 银行承兑 / COMMERCIAL_ACCEPT 商业承兑（封闭枚举，不建主数据表） */
    private String billType;
    /** 票据号：(tenant_id, bill_no) 唯一，防同一张票登记两次 */
    private String billNo;
    /** 出票人 */
    private String drawer;
    /** 承兑人（银承填银行名） */
    private String acceptor;

    private LocalDate issueDate;
    /** 到期日：逾期提示与贴现天数都按它算；不强制晚于今天（允许补录已到期票据） */
    private LocalDate dueDate;
    /** 票面金额 */
    private BigDecimal amount;

    /** 收票日：收票凭证日期取它而不是录入日（与 M77 claim_date 同口径） */
    private LocalDate receivedDate;

    /** 核销的应收：必须关联，否则 1122 掉了、账龄没行（D2） */
    private Long sourceReceivableId;
    private String sourceReceivableNo;
    /** 收票写下的 fin_settlement（method=BILL, settle_type=RECEIVE） */
    private Long settlementId;
    /** 收票凭证：借 1121 / 贷 1122 */
    private Long settleVoucherId;
    private String settleVoucherNo;

    /** 动作日（托收 / 贴现 / 背书 / 拒付共用） */
    private LocalDate actionDate;
    /** 动作凭证：BILL_COLLECT / BILL_DISCOUNT / BILL_DISHONOR；背书复用 PAYMENT 核销凭证 */
    private Long actionVoucherId;
    private String actionVoucherNo;

    /** 年贴现率，百分比数值（3.5 = 3.5%）；三列落库便于事后复核算法 */
    private BigDecimal discountRate;
    private Integer discountDays;
    private BigDecimal discountInterest;
    /** 实收 = 票面 − 贴现息，必须 > 0 */
    private BigDecimal netAmount;

    private Long endorseSupplierId;
    private Long endorsePayableId;
    private String endorsePayableNo;

    /** 拒付原因（必填 ≤200）：谁告知、凭什么 */
    private String dishonorReason;
    /** 拒付新开的应收（biz_type=BILL_DISHONOR），不回滚原应收 */
    private Long dishonorReceivableId;
    private String dishonorReceivableNo;

    /** 唯一可动作的状态：其余四个都是终态 */
    public boolean isActionable() {
        return STATUS_RECEIVED.equals(getStatus());
    }
}
