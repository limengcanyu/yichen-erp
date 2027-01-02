package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 附加税费率配置视图（M149）。
 */
@Data
public class SurchargeRateView {

    /** 城建税默认税率（市区 0.07 / 县城与镇 0.05 / 其他 0.01） */
    private BigDecimal cityRate;
    /** 教育费附加默认税率 */
    private BigDecimal eduRate;
    /** 地方教育附加默认税率 */
    private BigDecimal localEduRate;

    /** 是否有落库配置（false = 全用系统默认，页面提示「按默认值」） */
    private boolean configured;
}
