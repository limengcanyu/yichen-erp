package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 期初往来明细录入请求（M55）。
 *
 * <p>一个账套只有一张往来期初：整体提交、全量重建，不支持"改某一行"。
 * 见 docs/opening-arap-design.md D8。
 */
@Data
public class OpeningArapRequest {

    /** 期间 yyyy-MM，必须与科目期初（M34）同一期间 */
    private String period;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        /** AR = 期初应收（落 fin_receivable）/ AP = 期初应付（落 fin_payable） */
        private String direction;
        /** 客户（AR）或供应商（AP）id */
        private Long partnerId;
        /** 未结金额，必须 > 0 */
        private BigDecimal amount;
        /** 原单据/原发票日期，缺省期初日；不能晚于期初日 */
        private LocalDate bizDate;
        /** 到期日，缺省 bizDate + 往来单位账期天数 */
        private LocalDate dueDate;
        private String remark;
    }
}
