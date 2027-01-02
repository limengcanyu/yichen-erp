package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 附加税费计提单视图（M148）：台账详情与计提 / 作废的返回值共用。
 *
 * <p>{@code skipped=true} 表示「本期没有可计提的金额」（应纳 ≤ 0 或三项各自取整后合计为 0），
 * 此时不建单不出凭证，{@code reason} 说明原因——这类情况不该以 500 或红色错误告知用户。
 */
@Data
public class SurchargeDocView {

    private Long id;
    private String docNo;
    private String period;
    private LocalDate asOfDate;

    private BigDecimal baseAmount;
    private BigDecimal cityRate;
    private BigDecimal cityTax;
    private BigDecimal eduRate;
    private BigDecimal eduTax;
    private BigDecimal localEduRate;
    private BigDecimal localEduTax;
    private BigDecimal totalAmount;

    private Long voucherId;
    private String voucherNo;
    private String status;
    private Long reversedVoucherId;
    private LocalDate reversedDate;
    private String remark;

    private boolean skipped;
    private String reason;
}
