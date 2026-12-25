package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 银行流水行（M81）：一条流水 = 银行账上的一笔进出，勾对对象是企业侧的凭证现金分录。
 *
 * <p>口径见 docs/bank-reconciliation-design.md：
 * <ul>
 *   <li>金额只存正数，方向由 {@code inAmount / outAmount} 哪个非零决定（库上有 CHECK 兜底）</li>
 *   <li>{@code matchedLineId} 上有部分唯一索引：一条分录只能被一条流水匹配（D5）</li>
 *   <li>{@code IGNORED} 必须填原因，且不参与匹配与调节表（D8）</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_bank_statement_line")
public class FinBankStatementLine extends BaseEntity {

    public static final String MATCH_UNMATCHED = "UNMATCHED";
    public static final String MATCH_MATCHED = "MATCHED";
    public static final String MATCH_IGNORED = "IGNORED";

    public static final String TYPE_AUTO = "AUTO";
    public static final String TYPE_MANUAL = "MANUAL";

    private Long statementId;
    /** 冗余自对账单头：候选分录查询按它过滤，避免每次 join 头表 */
    private String accountCode;
    /** 对账单内行号，从 1 递增 */
    private Integer seq;

    private LocalDate tradeDate;
    private String summary;
    /** 对方户名 */
    private String counterparty;
    /** 银行流水号/回单号 */
    private String refNo;

    /** 收入（正数） */
    private BigDecimal inAmount;
    /** 支出（正数） */
    private BigDecimal outAmount;
    /** 银行给的当日余额（可空，仅展示） */
    private BigDecimal balance;

    private String matchStatus;
    private Long matchedVoucherId;
    private String matchedVoucherNo;
    /** 命中的 fin_voucher_line.id：部分唯一索引保证一条分录只被一条流水占用 */
    private Long matchedLineId;
    /** AUTO / MANUAL */
    private String matchedType;
    private LocalDateTime matchedAt;
    /** 忽略原因（IGNORED 必填） */
    private String ignoreReason;

    /** 派生字段（不入库）：所属对账单号，调节表与详情里直接显示 */
    @TableField(exist = false)
    private String statementNo;

    public boolean isMatched() {
        return MATCH_MATCHED.equals(matchStatus);
    }

    public boolean isIgnored() {
        return MATCH_IGNORED.equals(matchStatus);
    }

    /** 金额（正数）与方向：IN = 银行收入，OUT = 银行支出 */
    public BigDecimal amount() {
        return inAmount != null && inAmount.signum() > 0 ? inAmount
                : outAmount == null ? BigDecimal.ZERO : outAmount;
    }

    public String direction() {
        return inAmount != null && inAmount.signum() > 0 ? "IN" : "OUT";
    }
}
