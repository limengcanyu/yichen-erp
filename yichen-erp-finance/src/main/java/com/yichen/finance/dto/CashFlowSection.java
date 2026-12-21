package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 现金流量表的一节（经营活动 / 投资活动 / 筹资活动）。
 * <p>
 * 三节恒存在，本期无发生也返回空 rows + net=0，让页面能稳定渲染「本期无发生」。
 */
@Data
public class CashFlowSection {
    /** OPERATING / INVESTING / FINANCING */
    private String category;
    /** 节标题，如「经营活动产生的现金流量」 */
    private String categoryName;
    private List<CashFlowRow> rows = new ArrayList<>();
    /** 本节净额 = Σ rows.amount（含未归类部分不计入本节） */
    private BigDecimal net = BigDecimal.ZERO;
}
