package com.yichen.report.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 委外加工费结算视图响应（M62）。 */
@Data
public class SubcontractSettlementResponse {

    /** 截止日（含当天） */
    private LocalDate asOf;
    private List<SubcontractSettlementRow> rows = new ArrayList<>();
    private SubcontractSettlementTotals total = new SubcontractSettlementTotals();
    private SubcontractSettlementCheck check = new SubcontractSettlementCheck();
}
