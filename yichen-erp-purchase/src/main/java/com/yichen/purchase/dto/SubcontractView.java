package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外加工单详情（M60，M62 补加工费结算）。
 *
 * <p>小计各回答一个问题：{@code issuedAmount} 在外有多少料、
 * {@code outsideMaterialAmount} 还没收回（或退）的料值多少钱、{@code receivedQty} 收回来多少件；
 * 加工费拆成三个数（M62）：{@code accruedProcessingAmount} 收货累计应计多少（欠过多少）、
 * {@code settledProcessingAmount} 已付多少、{@code unpaidProcessingAmount} 未付多少。</p>
 *
 * <p><b>M62 改名</b>：原 {@code paidProcessingAmount} 语义其实是「应计」，却在前端显示成「已付加工费」
 * ——用户会以为钱已付出。这里改名并补真已付/未付，不再保留旧字段（见 docs/subcontract-settlement-design.md D12）。</p>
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

    /** 外部单号：MES 工单号（M118，手工开单为空） */
    private String externalNo;
    /** 来源类型：MES_WO（M118） */
    private String sourceType;
    /** 来源定位：MES 工序序号（M118） */
    private String sourceRef;

    /**
     * 本次操作产生的发料单号（只有 {@code issue(...)} 会填）。
     * <p>开放平台回执要「本次」的单号，不能从 {@link #issues} 猜——该列表是
     * 「日期倒序 + id 倒序」，取最后一条拿到的是<b>最旧</b>的那张（真机实测：
     * 本次新建 SCL202612-011，回执却返回 SCL202612-010）。</p>
     */
    private String lastIssueNo;

    /**
     * 本次操作产生的收货单号（只有 {@code receive(...)} 会填）。
     * <p>与 {@link #lastIssueNo} 同因：{@code receipts} 列表是倒序，调用方拿「最后一条」会取到最旧的一张。</p>
     */
    private String lastReceiptNo;

    /**
     * 本次操作产生的退货单号（只有 {@code returnComponents(...)} 会填）。
     * <p>M121：{@code returns} 列表同样是倒序，取「最后一条」会拿到最旧的一张。</p>
     */
    private String lastReturnNo;

    private List<SubcontractItemView> items = new ArrayList<>();
    private List<SubcontractDocView> issues = new ArrayList<>();
    private List<SubcontractDocView> receipts = new ArrayList<>();
    private List<SubcontractDocView> returns = new ArrayList<>();

    private BigDecimal orderedQty = BigDecimal.ZERO;
    private BigDecimal receivedQty = BigDecimal.ZERO;
    private BigDecimal issuedAmount = BigDecimal.ZERO;
    private BigDecimal outsideMaterialAmount = BigDecimal.ZERO;
    /** 应计加工费 = Σ 收货单 processing_amount（含已付，是「欠过多少」） */
    private BigDecimal accruedProcessingAmount = BigDecimal.ZERO;
    /** 已付 = 该单所有应付的核销流水重放（不读 settled_amount） */
    private BigDecimal settledProcessingAmount = BigDecimal.ZERO;
    /** 未付 = 应计 − 已付；为负说明账脏，不抹平 */
    private BigDecimal unpaidProcessingAmount = BigDecimal.ZERO;
    /** 已开票加工费 = 该单所有应付的进项发票净额按截止日重放（正票加、红字减、作废不计） */
    private BigDecimal invoicedProcessingAmount = BigDecimal.ZERO;
    /** 未开票 = 应计 − 已开票；为负说明票比账多，不抹平。与「未付」无包含关系（M63 D6） */
    private BigDecimal uninvoicedProcessingAmount = BigDecimal.ZERO;
    /** 最早到期日（未结应付里最早的那个；全部结清或无应付时为 null） */
    private LocalDate earliestDueDate;
    /** 逾期天数 = 今天 − 最早到期日；未付 ≤ 0 或无到期日为 null */
    private Integer overdueDays;
    /** 应付单号（最多 3 个，用「、」连接），供用户去应付页核销 */
    private String payableNos;

    /** 关单提示（未收完 / 还有料在外时给出） */
    private String closeNotice;

    private boolean canEdit;
    private boolean canSubmit;
    private boolean canAudit;
    private boolean canIssue;
    private boolean canReceive;
    private boolean canClose;
}
