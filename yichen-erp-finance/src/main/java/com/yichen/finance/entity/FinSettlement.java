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

    /** 展示字段：对应凭证号（未记账为 null），不落库 */
    @TableField(exist = false)
    private String voucherDocNo;

    /** 展示字段：凭证状态 POSTED / VOID（未记账为 null），不落库 */
    @TableField(exist = false)
    private String voucherStatus;
}
