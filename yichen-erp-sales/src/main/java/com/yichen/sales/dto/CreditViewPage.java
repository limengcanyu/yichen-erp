package com.yichen.sales.dto;

import lombok.Data;

import java.util.List;

/**
 * 信用视图分页结果（M47）。{@code truncated=true} 表示客户数超过上限被截断——
 * 这时 total 只代表「参与计算的客户数」，页面要提示收窄关键词（设计 §5⑦）。
 */
@Data
public class CreditViewPage {
    private List<CreditViewRow> records;
    private long total;
    private boolean truncated;
}
