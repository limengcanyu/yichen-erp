package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;

@Data
public class InvoiceIssueRequest {
    private String invoiceNo;
    private String invoiceTitle;
    private String taxNo;
    private LocalDate invoiceDate;
}
