package com.yichen.report.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 委外台账（M61）分页响应：records 是当前页，summary 是当前筛选的全量合计。 */
@Data
public class SubcontractLedgerResponse {

    private List<SubcontractLedgerRow> records = new ArrayList<>();
    private long total;
    private SubcontractLedgerSummary summary = new SubcontractLedgerSummary();
}
