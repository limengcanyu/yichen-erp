package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 委外加工费结算明细（M62）：一行 = 一张委外收货单。
 *
 * <p>三个金额的关系与口径见 {@code docs/subcontract-settlement-design.md} D2：
 * {@code processingAmount}（应计，收货单上的加工费）− {@code settledAmount}（该应付的核销流水重放）
 * = {@code unpaidAmount}。**不是**拿 {@code payableAmount} 算未付——应付金额若被手工改过，
 * 差额要靠 {@code amountMismatch} 暴露出来，而不是悄悄改变「未付」的口径。
 */
@Data
public class SubcontractSettlementLine {

    private Long receiptId;
    private String receiptNo;
    private LocalDate receiptDate;
    private Long subcontractId;
    private String subcontractNo;
    private Long supplierId;
    private String supplierName;

    /** 应收计：收货单 processing_amount（料钱不在内） */
    private BigDecimal processingAmount;
    /** 已核销（截至 asOf 重放） */
    private BigDecimal settledAmount;
    /** 未付 = 应计 − 已付，**不抹平负数**（负数=已付超过应计，进体检） */
    private BigDecimal unpaidAmount;
    /** 已开进项票（截至 asOf 重放：正票加、红字减、作废不计，M63） */
    private BigDecimal invoicedAmount;
    /** 未开票 = 应计 − 已开票，**不抹平负数**（票比账多）；与「未付」无包含关系 */
    private BigDecimal uninvoicedAmount;

    /** 收货单上记的应付 id（可为空：加工费为 0 时本来就没有应付） */
    private Long payableId;
    /** 真查到的应付 id（为空而 payableId 不为空 = 应付已被删，体检项一） */
    private Long payableFoundId;
    private String payableNo;
    private BigDecimal payableAmount;
    /** 应付上的「已开票金额」当前值（只为体检项四对比，口径不用它） */
    private BigDecimal payableInvoicedAmount;

    /** 到期日：优先应付上的 due_date，为空时按「收货日 + 供应商账期」推算（见 estimatedDue） */
    private LocalDate dueDate;
    private boolean estimatedDue;
    /** 逾期天数 = asOf − dueDate；未付 ≤ 0 或无到期日为 null */
    private Integer overdueDays;

    /** processing_amount &gt; 0 但没挂上应付（体检项一） */
    private boolean missingPayable;
    /** 应付金额与加工费不等（超过 1 分，体检项三） */
    private boolean amountMismatch;
    /** 应付当前已开票金额 ≠ 发票净额（超过 1 分，体检项四，M63） */
    private boolean invoicedMismatch;
}
