package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 期初往来明细视图（M55）。
 *
 * <p>往来明细与科目余额（M34）是「同一件事的明细侧与总额侧」：
 * 明细合计应与期初凭证 {@code 1122 应收账款} / {@code 2202 应付账款} 的净额一致，
 * 差额只提示不拦截（见设计 D4）。
 */
@Data
public class OpeningArapView {

    /** 是否已录过期初往来 */
    private boolean exists;
    /** 期间，取自科目期初；没有科目期初时为 null（页面提示先录科目余额） */
    private String period;
    private LocalDate openingDate;

    /** 期初应收合计 */
    private BigDecimal receivableTotal = BigDecimal.ZERO;
    /** 期初应付合计 */
    private BigDecimal payableTotal = BigDecimal.ZERO;
    /** 期初凭证 1122 借方净额（借 − 贷） */
    private BigDecimal glReceivable = BigDecimal.ZERO;
    /** 期初凭证 2202 贷方净额（贷 − 借） */
    private BigDecimal glPayable = BigDecimal.ZERO;
    /** 明细 − 总账；正数 = 明细多录 */
    private BigDecimal arDifference = BigDecimal.ZERO;
    private BigDecimal apDifference = BigDecimal.ZERO;

    /** 已发生核销的行数；> 0 时前端禁用「保存重建」（设计 D7） */
    private int settledCount;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private String direction;
        private Long partnerId;
        private String partnerCode;
        private String partnerName;
        private String docNo;
        private BigDecimal amount;
        private BigDecimal settledAmount;
        private LocalDate bizDate;
        private LocalDate dueDate;
        private String status;
        private String remark;
    }
}
