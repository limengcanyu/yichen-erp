package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 附加税费计提预览（M148，只算不写）。
 *
 * <p>基数是「同期应纳增值税额」（M147 申报底稿的 {@code payable}），这里把 M147 的销项 / 进项 /
 * 期初留抵一并带出来，让页面能自己勾稽「为什么基数是这个数」，而不是只给一个数让人猜。
 */
@Data
public class SurchargePreviewView {

    private String period;
    private LocalDate asOfDate;

    /** M147 勾稽项（只读回显） */
    private BigDecimal outputNet;
    private BigDecimal inputNet;
    private BigDecimal openingCredit;
    /** 应纳增值税额 = 销项净 − 进项净 − 期初留抵；正数才有附加税 */
    private BigDecimal payable;
    /** 计税基数 = max(0, payable) */
    private BigDecimal baseAmount;

    private BigDecimal cityRate;
    private BigDecimal cityTax;
    private BigDecimal eduRate;
    private BigDecimal eduTax;
    private BigDecimal localEduRate;
    private BigDecimal localEduTax;
    /** 三项之和 */
    private BigDecimal totalAmount;

    /** 本期是否可计提；false 时 reason 必有值 */
    private boolean skipped;
    private String reason;

    /** 同期间已有有效计提单（此时生成会被拒，需先作废） */
    private Long existingDocId;
    private String existingDocNo;

    /** 期间是否已关账 */
    private boolean periodClosed;
}
