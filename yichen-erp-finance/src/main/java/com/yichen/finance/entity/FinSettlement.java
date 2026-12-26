package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 往来核销流水（收款/付款留痕）
 * <p>每次核销同步生成一张凭证（bizType = RECEIPT / PAYMENT、bizId = 本行 id），
 * 见 docs/settlement-voucher-design.md
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_settlement")
public class FinSettlement extends BaseEntity {
    private String settleType;
    private Long targetId;
    private BigDecimal amount;
    private LocalDate settleDate;
    private String method;

    /**
     * M64：method = PREPAY 时指向 fin_prepayment.id ——「这笔冲抵花的是哪张预付单」。
     * <p>作废冲抵时靠它把钱退回预付余额；普通核销为 null。
     */
    private Long prepaymentId;

    /**
     * M101：付款批 id —— 该行由「付款批执行」产生时为非空，<b>此时本行不出凭证</b>，
     * 凭证（biz_type = PAYMENT_RUN）由批次承担。
     * <p>{@code ArapService.reverseSettlement} 对带 batchId 的行直接拒绝（作废整批才对），
     * 否则会「回退一张应付、但批次凭证与银行支出还在」。
     */
    private Long batchId;

    /**
     * 作废日期（M50/V58）：status 置 REVERSED 的同一次 update 写入。
     * <p>账龄表做「asOf 时点重放」要用它判断「当时这笔核销是否已作废」；
     * 不能用 updated_time（任何无关更新都会刷新它）。
     */
    private LocalDate reversedDate;

    /** 展示字段：对应凭证号（未记账为 null），不落库 */
    @TableField(exist = false)
    private String voucherDocNo;

    /** 展示字段：凭证状态 POSTED / VOID（未记账为 null），不落库 */
    @TableField(exist = false)
    private String voucherStatus;

    /**
     * 展示字段：红冲凭证号（未作废为 null），不落库。
     * <p>靠 biz_type = SETTLE_REVERSAL + biz_id = 本行 id 反查，不加列（见 docs/settlement-reversal-design.md §5-Q3）
     */
    @TableField(exist = false)
    private String reversalDocNo;

    /** 状态常量：正常核销（V12 默认值） */
    public static final String STATUS_NORMAL = "NORMAL";
    /** 状态常量：已作废（已出红冲凭证、应收应付已回退） */
    public static final String STATUS_REVERSED = "REVERSED";
}
