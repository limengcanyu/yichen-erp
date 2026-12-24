package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外加工单详情（M60）。
 *
 * <p>四个小计分别回答四个问题：{@code issuedAmount} 在外有多少料、
 * {@code outsideMaterialAmount} 还没收回（或退）的料值多少钱、
 * {@code paidProcessingAmount} 累计欠/付多少加工费、{@code receivedQty} 收回来多少件。</p>
 */
@Data
public class SubcontractView {

    private Long id;
    private String docNo;
    private Long supplierId;
    private String supplierName;
    private Long warehouseId;
    private String warehouseName;
    private LocalDate subcontractDate;
    private String status;
    private BigDecimal totalProcessingAmount;
    private String rejectReason;
    private String remark;
    private Long auditorId;
    private LocalDateTime auditTime;

    private List<SubcontractItemView> items = new ArrayList<>();
    private List<SubcontractDocView> issues = new ArrayList<>();
    private List<SubcontractDocView> receipts = new ArrayList<>();
    private List<SubcontractDocView> returns = new ArrayList<>();

    private BigDecimal orderedQty = BigDecimal.ZERO;
    private BigDecimal receivedQty = BigDecimal.ZERO;
    private BigDecimal issuedAmount = BigDecimal.ZERO;
    private BigDecimal outsideMaterialAmount = BigDecimal.ZERO;
    private BigDecimal paidProcessingAmount = BigDecimal.ZERO;

    /** 关单提示（未收完 / 还有料在外时给出） */
    private String closeNotice;

    private boolean canEdit;
    private boolean canSubmit;
    private boolean canAudit;
    private boolean canIssue;
    private boolean canReceive;
    private boolean canClose;
}
