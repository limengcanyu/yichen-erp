package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 附加税费率配置（M149，单行/租户，设计见 {@code docs/tax-payment-design.md} D8）。
 *
 * <p>M148 的取值链是「上一张计提单快照 → 默认 7%」，一个租户在两个纳税地（市区 7% + 县城 5%）
 * 就没法配。本表只<b>影响默认值</b>，不改变「税率落单据快照」这条：用户在计提页仍可改，
 * 改动只落单据，不改配置。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_surcharge_rate")
public class FinSurchargeRate extends BaseEntity {

    /** 城建税默认税率：市区 0.07 */
    private BigDecimal cityRate;
    /** 教育费附加默认税率：0.03 */
    private BigDecimal eduRate;
    /** 地方教育附加默认税率：0.02 */
    private BigDecimal localEduRate;
}
