package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 应付票据（M80）：开票登记即记账并核销应付，之后到期付款 / 退票两个终态动作。
 *
 * <p>口径见 docs/bill-payable-design.md：
 * <ul>
 *   <li>开票 = 借 2202 应付账款 / 贷 2201 应付票据，必须关联一张未结应付（D2）</li>
 *   <li>两个动作都从 {@link #STATUS_ISSUED} 出发，且都是终态，没有任何反做（D7）</li>
 *   <li>不提供删除：开票即记账，凭证生成后单据不能消失（D6）</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_bill_payable")
public class FinBillPayable extends BaseEntity {

    /** 已开立：已核销应付，等待到期付款 / 退票 */
    public static final String STATUS_ISSUED = "ISSUED";
    /** 已付款（借 2201 / 贷 1002） */
    public static final String STATUS_PAID = "PAID";
    /** 已退票（借 2201 / 贷 2202，并新开一张 BILL_PAYABLE_DISHONOR 应付） */
    public static final String STATUS_DISHONORED = "DISHONORED";

    public static final String TYPE_BANK_ACCEPT = "BANK_ACCEPT";
    public static final String TYPE_COMMERCIAL_ACCEPT = "COMMERCIAL_ACCEPT";

    private Long supplierId;
    /** 冗余供应商名：finance 不依赖 base，由前端下拉带上落库（M79 customerName 同款） */
    private String supplierName;

    /** BANK_ACCEPT 银行承兑 / COMMERCIAL_ACCEPT 商业承兑（封闭枚举，不建主数据表） */
    private String billType;
    /** 我方开出的票据号：(tenant_id, bill_no) 唯一，防同一张票登记两次 */
    private String billNo;
    /** 收款人：默认取供应商名，可改（集团内代收） */
    private String payee;
    /** 承兑人：银承填银行名，商承填我方公司名 */
    private String acceptor;

    private LocalDate issueDate;
    /** 到期日：逾期提示与「哪几张票要到期」都按它算；不强制晚于今天 */
    private LocalDate dueDate;
    /** 票面金额 */
    private BigDecimal amount;

    /** 核销的应付：必须关联，否则借 2202 掉了、账龄没行（D2） */
    private Long sourcePayableId;
    private String sourcePayableNo;
    /** 开票写下的 fin_settlement（method=BILL_PAYABLE, settle_type=PAY） */
    private Long settlementId;
    /** 开票凭证：借 2202 / 贷 2201（biz_type=BILL_ISSUE） */
    private Long settleVoucherId;
    private String settleVoucherNo;

    /** 付款日：允许早于到期日（提前付款是真实业务） */
    private LocalDate payDate;
    /** 付款凭证：借 2201 / 贷 1002（biz_type=BILL_PAY，不经 fin_settlement，D13） */
    private Long payVoucherId;
    private String payVoucherNo;

    private LocalDate dishonorDate;
    /** 退票原因（必填 ≤200）：谁告知、凭什么 */
    private String dishonorReason;
    /** 退票凭证：借 2201 / 贷 2202（biz_type=BILL_PAYABLE_DISHONOR） */
    private Long dishonorVoucherId;
    private String dishonorVoucherNo;
    /** 退票新开的应付（biz_type=BILL_PAYABLE_DISHONOR），不回滚原应付 */
    private Long dishonorPayableId;
    private String dishonorPayableNo;

    /** 唯一可动作的状态：其余两个都是终态 */
    public boolean isActionable() {
        return STATUS_ISSUED.equals(getStatus());
    }
}
