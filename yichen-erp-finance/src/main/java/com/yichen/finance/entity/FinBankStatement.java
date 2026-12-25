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
 * 银行对账单（M81）：按月一个银行存款科目一张，头带银行给的期初/期末余额。
 *
 * <p>口径见 docs/bank-reconciliation-design.md：
 * <ul>
 *   <li>对账主体是银行存款科目本身，不建账户主数据表（D1）</li>
 *   <li>一期一账户只能一张：两张同期对账单会有两个 {@code end_balance}，调节表说不清用哪个（D6）</li>
 *   <li>{@code CONFIRMED} 后禁改行、禁匹配，只能重开（必填原因，D9）</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_bank_statement")
public class FinBankStatement extends BaseEntity {

    /** 编辑中：可改头、可增删改行、可匹配 */
    public static final String STATUS_DRAFT = "DRAFT";
    /** 已确认：禁改行、禁匹配，只能重开 */
    public static final String STATUS_CONFIRMED = "CONFIRMED";

    /** 银行存款科目编码（对账主体），建单后不可修改 */
    private String accountCode;
    /** 冗余科目名：finance 自己查 fin_account 填，不跨模块 */
    private String accountName;
    /** yyyy-MM，与 fin_period.period 同格式 */
    private String period;

    /** 银行对账单期初余额（银行给的数） */
    private BigDecimal beginBalance;
    /** 银行对账单期末余额：调节表的 bankEnd */
    private BigDecimal endBalance;

    /** 派生冗余：流水行数 */
    private Integer lineCount;
    /** 派生冗余：期间收入合计 */
    private BigDecimal inTotal;
    /** 派生冗余：期间支出合计 */
    private BigDecimal outTotal;

    private Long confirmBy;
    private LocalDateTime confirmTime;
    private String reopenReason;
    private LocalDateTime reopenTime;
    private Long reopenBy;

    /**
     * 派生字段（不入库）：{@code |end_balance - (begin_balance + in_total - out_total)| >= 0.01}。
     * <p>只提示不拦：银行对账单因手续/利息未单列时本期初+流水合计本就与期末不等（§5.5）。
     */
    @TableField(exist = false)
    private Boolean balanceMismatch;

    public boolean isDraft() {
        return STATUS_DRAFT.equals(getStatus());
    }

    /** 期间首日 / 末日：调节表的 t0 / t1 都按它算（§5.4） */
    public LocalDate periodFrom() {
        return period == null ? null : LocalDate.parse(period + "-01");
    }

    public LocalDate periodTo() {
        LocalDate from = periodFrom();
        return from == null ? null : from.withDayOfMonth(from.lengthOfMonth());
    }

    /**
     * 自平差额：{@code 期末 − (期初 + 收入 − 支出)}。
     *
     * <p><b>「自平」不等于「相符」</b>：这里只能判这张对账单自己的三个数是否自洽，
     * 真正的「相符」要算四类未达项（调节表的 {@code diff}，M81 §5.4）。
     * M82 矩阵与 M81 的 {@code balanceMismatch} 共用这一份判定（坑 61：判定不复制第二份）。</p>
     */
    public BigDecimal selfDiff() {
        BigDecimal expected = nvl(getBeginBalance())
                .add(nvl(getInTotal()))
                .subtract(nvl(getOutTotal()));
        return expected.subtract(nvl(getEndBalance()));
    }

    /** {@code |selfDiff| < 0.01} 视为自平（阈值按界面两位小数精度取，坑 42） */
    public boolean isSelfBalanced() {
        return selfDiff().abs().compareTo(new BigDecimal("0.01")) < 0;
    }

    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
