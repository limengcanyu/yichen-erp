package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** 新建/修改费用报销单（M77）：头字段 + 明细行；合计由服务端重算（D7） */
@Data
public class ExpenseClaimSaveRequest {

    private LocalDate claimDate;
    private Long claimantId;
    private String claimantName;
    private String deptName;
    /** TRAVEL / OFFICE / ENTERTAIN / FREIGHT / OTHER */
    private String expenseType;
    /** UNPAID / CASH / BANK */
    private String payMethod;
    /** CASH→1001 / BANK→1002，UNPAID 传空 */
    private String cashSubjectCode;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        /** 6 开头的启用 EXPENSE 科目 */
        private String subjectCode;
        /** 必须 > 0（坑 35） */
        private BigDecimal amount;
        private String summary;
    }
}
