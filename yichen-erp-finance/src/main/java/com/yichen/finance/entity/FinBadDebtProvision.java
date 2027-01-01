package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 应收坏账准备计提单（M142，设计见 {@code docs/bad-debt-provision-design.md}）。
 *
 * <p>一张单 = 一个期间的一次计提：按账龄四档金额 × 四档比例算出<b>目标准备</b>，
 * 与 {@code 1231 坏账准备} 当前贷方余额比较，差额补提（借 6702/贷 1231）或冲回（反向）。
 *
 * <p>四档金额与比例都要落库快照（D8）——账龄随时间滚动，事后必须能复现「当时是按哪些金额和比例算出来的」。
 *
 * <p>{@code status} / {@code remark} / {@code docNo} 来自 {@link BaseEntity}，这里不重复声明
 * （重复声明会与父类字段冲突，MyBatis-Plus 直接启动失败）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_bad_debt_provision")
public class FinBadDebtProvision extends BaseEntity {

    /** 已计提（本期唯一有效单，见 DDL 部分唯一索引） */
    public static final String STATUS_POSTED = "POSTED";
    /** 已作废 */
    public static final String STATUS_REVERSED = "REVERSED";

    /** 期间 yyyy-MM */
    private String period;
    /** 计提基准日 = 凭证日期 */
    private LocalDate asOfDate;

    /** 账龄 0~30 天未结应收（含 30，与 AgingService 同源） */
    @TableField("bucket_0_30")
    private BigDecimal bucket0To30;
    @TableField("bucket_31_60")
    private BigDecimal bucket31To60;
    @TableField("bucket_61_90")
    private BigDecimal bucket61To90;
    @TableField("bucket_over_90")
    private BigDecimal bucketOver90;

    /** 四档比例快照，0.01 = 1% */
    @TableField("rate_0_30")
    private BigDecimal rate0To30;
    @TableField("rate_31_60")
    private BigDecimal rate31To60;
    @TableField("rate_61_90")
    private BigDecimal rate61To90;
    @TableField("rate_over_90")
    private BigDecimal rateOver90;

    /** 目标准备 = Σ(档金额 × 档比例) */
    private BigDecimal targetAmount;
    /** 计提前 1231 贷方余额（取正数） */
    private BigDecimal openingBalance;
    /** target − opening：正数补提、负数冲回 */
    private BigDecimal diffAmount;

    private Long voucherId;
    private Long reversedVoucherId;
    /** 作废日期（操作当天），红冲凭证落原期间期末 */
    private LocalDate reversedDate;
}
