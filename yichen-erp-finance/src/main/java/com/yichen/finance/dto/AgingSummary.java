package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 账龄汇总响应（M50）。
 * <p>口径见 docs/ar-ap-aging-design.md。
 */
@Data
public class AgingSummary {

    /** 截止日 */
    private LocalDate asOf;
    /** 账龄基准：BIZ_DATE / DUE_DATE */
    private String basis;
    /** RECEIVABLE / PAYABLE */
    private String type;

    /** 按未结合计降序 → 最长逾期降序 → 编码升序 */
    private List<AgingPartnerRow> rows = new ArrayList<>();
    /** 当前筛选结果的合计 */
    private AgingTotal total = new AgingTotal();
}
