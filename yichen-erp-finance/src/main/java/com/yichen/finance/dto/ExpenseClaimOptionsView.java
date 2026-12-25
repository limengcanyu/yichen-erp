package com.yichen.finance.dto;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.util.List;

/** 报销单下拉字典（M77）：费用科目 / 费用类别 / 支付方式 */
@Data
public class ExpenseClaimOptionsView {

    /** 可记账的费用科目：6 开头的启用 EXPENSE（D2；5001/5002 也是 EXPENSE，必须靠编码前缀排除） */
    private List<SubjectOptionView> subjects;
    /** 费用类别枚举（TRAVEL/OFFICE/ENTERTAIN/FREIGHT/OTHER），不建主数据表（D9/Q7） */
    private List<Option> expenseTypes;
    /** 支付方式枚举：UNPAID/CASH/BANK（D3 封闭） */
    private List<Option> payMethods;

    @Data
    @AllArgsConstructor
    public static class Option {
        private String value;
        private String label;
        /** 类别 → 默认费用科目（前端选中后自动带出，用户可改） */
        private String defaultSubjectCode;
    }
}
