package com.yichen.report.dto;

import lombok.Data;

import java.util.List;

/** 序列号反查分页结果（M71）：`total` 与 `summary` 来自独立汇总查询，不随分页变化 */
@Data
public class SerialSearchPage {

    private List<SerialRow> rows;
    private long total;
    private SerialSummary summary;
}
