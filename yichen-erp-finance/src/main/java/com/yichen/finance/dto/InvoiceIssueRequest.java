package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;

@Data
public class InvoiceIssueRequest {
    private String invoiceNo;
    private String invoiceTitle;
    private String taxNo;
    private LocalDate invoiceDate;
    /**
     * 少开结清（M104）：本次开票额小于应付剩余可开票额时，显式声明「差额不再开票」，
     * 差额计入 1404 材料成本差异。开满/开超时该标志无意义（本来就结清）。
     */
    private Boolean finalSettle;
}
