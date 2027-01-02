package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 附加税费计提单（M148，设计见 {@code docs/surcharge-provision-design.md}）。
 *
 * <p>一张单 = 一个期间的一次计提：基数取同期 M147 申报底稿的<b>应纳增值税额</b>正数部分（D1），
 * 按城建税 / 教育费附加 / 地方教育附加三个税率算出三项税额，合计挂 {@code 6403 税金及附加}
 * （借 6403 合计 1 行 / 贷 2221-03、2221-04、2221-05）。
 *
 * <p>三项税率都要落库快照（D2）——城建税率按纳税人所在地 7%/5%/1% 不同，事后必须能复现
 * 「当时是按哪几个点算出来的」；三个税率不建配置表，默认取上一张计提单的快照。
 *
 * <p>{@code status} / {@code remark} / {@code docNo} 来自 {@link BaseEntity}，这里不重复声明。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_surcharge_provision")
public class FinSurchargeProvision extends BaseEntity {

    /** 已计提（本期唯一有效单，见 DDL 部分唯一索引） */
    public static final String STATUS_POSTED = "POSTED";
    /** 已作废 */
    public static final String STATUS_REVERSED = "REVERSED";

    /** 期间 yyyy-MM */
    private String period;
    /** 计提基准日 = 凭证日期（期间期末，晚于今天时取今天） */
    private LocalDate asOfDate;

    /** 计税基数 = 同期应纳增值税额（正数），D1 */
    private BigDecimal baseAmount;

    /** 城建税率快照：0.07 / 0.05 / 0.01 */
    private BigDecimal cityRate;
    /** 城建税 = round(基数 × 城建税率, 2) */
    private BigDecimal cityTax;
    /** 教育费附加率快照，默认 0.03 */
    private BigDecimal eduRate;
    private BigDecimal eduTax;
    /** 地方教育附加率快照，默认 0.02 */
    private BigDecimal localEduRate;
    private BigDecimal localEduTax;

    /** 三项之和（分项各自取整到分后相加，D3） */
    private BigDecimal totalAmount;

    private Long voucherId;
    private Long reversedVoucherId;
    /** 作废日期（操作当天），红冲凭证仍落原期间 */
    private LocalDate reversedDate;
}
