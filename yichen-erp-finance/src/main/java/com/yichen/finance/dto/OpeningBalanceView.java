package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 期初余额回显：一张 biz_type = OPENING 的凭证的视图
 */
@Data
public class OpeningBalanceView {

    /** 是否已录入期初 */
    private boolean exists;
    /** 启用期间 yyyy-MM（从凭证 bizNo「期初-yyyy-MM」解析） */
    private String period;
    /** 期初日期 = 启用期间首日 - 1 天 */
    private LocalDate voucherDate;
    private String voucherNo;
    private BigDecimal totalAmount;
    private int lineCount;
    /** 期初日期之后已有多少张业务凭证：改期初会改变这些月份的余额起点，页面要提示 */
    private long laterVoucherCount;
    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private String subjectCode;
        private String subjectName;
        private String category;
        private BigDecimal debitAmount;
        private BigDecimal creditAmount;
    }
}
