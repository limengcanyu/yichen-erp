package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 期初余额录入请求：用户只填启用期间（yyyy-MM），期初日期由后端算成「期间首日 - 1 天」。
 * 见 docs/opening-balance-design.md §2.2
 */
@Data
public class OpeningBalanceRequest {

    /** 启用期间 yyyy-MM；期初余额代表「该期间之前」的累计 */
    private String period;

    private List<Line> lines;

    @Data
    public static class Line {
        private String subjectCode;
        private BigDecimal debitAmount;
        private BigDecimal creditAmount;
    }
}
