package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 委外台账一行（M61）：一行一张委外单。
 *
 * <p>{@code outsideAmount} 与 {@code SubcontractService.buildView().outsideMaterialAmount} 是同一个公式的
 * 两份实现（发料 − 已转出组件成本 − 退料，负数归零），改一处必须改另一处；
 * {@code SubcontractLedgerTest} 用同一批造数同时断言两边相等。
 */
@Data
public class SubcontractLedgerRow {

    private Long id;
    private String docNo;
    private Long supplierId;
    private String supplierName;
    private LocalDate subcontractDate;
    private String status;

    /** 成品订单数量合计 */
    private BigDecimal orderedQty;
    /** 已收货数量合计 */
    private BigDecimal receivedQty;
    /** 待收数量 = 订单 − 已收（负数归零） */
    private BigDecimal pendingQty;

    /** 加工费合计（单头） */
    private BigDecimal totalProcessingAmount;
    /** 已发料金额（1408 借方归集） */
    private BigDecimal issuedAmount;
    /** 已随收货转出的组件成本（1408 贷方） */
    private BigDecimal receivedComponentAmount;
    /** 已付加工费（只算加工费，不含料钱，坑 97） */
    /** 应计加工费 = Σ 收货单 processing_amount（M62 由 paidProcessingAmount 改名：原名与前端的「已付」标签一起误导了半年） */
    private BigDecimal accruedProcessingAmount;
    /** 已退料金额（1408 贷方） */
    private BigDecimal returnedAmount;

    /** 在供应商处的料（1408 上还占着的钱） */
    private BigDecimal outsideAmount;
    /** 损耗待处理：收完了但料钱还有余额 */
    private BigDecimal lossAmount;
    /** 最后变动日 = max(发料日, 退料日, 收货日)，无子单时取委外日期 */
    private LocalDate lastMoveDate;
    /** 在外天数 = 今天 − 最后变动日 */
    private Integer daysOutside;

    /** 收完了但还有在外金额（损耗/关单后残留） */
    private boolean lossPending;
    /** 已关单但仍挂着在外料 —— 最需要人工处理的一类 */
    private boolean closedWithOutside;
}
