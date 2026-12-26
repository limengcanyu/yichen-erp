package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 收款批（M102）：一张单号对应**一次客户实际到账**。设计见 {@code docs/receipt-run-design.md}。
 *
 * <p>形状与 M101 付款批镜像：一个客户 + 一种收款方式 + 一天（D1）。客户按对账单总额打一笔款、
 * 抵掉 6 张出库单，是应收侧最常见的形状；逐张核销会造出 6 张凭证、6 行 1002 借方，
 * 而银行流水只有 1 行（M81 按金额一对一勾对）。
 *
 * <p><b>整批只出 1 张凭证</b>（D2）：借 1001|1002 合计一行、贷 1122 每张应收一行。
 * {@code fin_settlement} 行仍逐张应收落（带 {@code batch_id} + {@code batch_type=RECEIPT_RUN}），
 * 凭证归属批次，{@code ArapService.reverseSettlement} 对它们拒绝并要求作废整批（D5）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_receipt_run")
public class FinReceiptRun extends BaseEntity {

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_POSTED = "POSTED";
    public static final String STATUS_VOID = "VOID";

    /** 单号 RC + yyyyMMdd + 3 位 */
    private String docNo;
    private Long customerId;
    /** CASH / BANK / OTHER，整批一个（科目由 ArapService.settleSubject 决定） */
    private String method;
    private LocalDate receiptDate;
    private BigDecimal totalAmount;
    private Integer itemCount;
    private String status;
    private Long voucherId;
    private String voucherNo;
    private String remark;

    /** 展示字段：客户名，page / detail 两个出口都要填（坑 58） */
    @TableField(exist = false)
    private String customerName;

    /** 展示字段：明细行，仅 detail 返回 */
    @TableField(exist = false)
    private List<FinReceiptRunItem> items;

    public boolean isDraft() {
        return STATUS_DRAFT.equals(status);
    }

    public boolean isPosted() {
        return STATUS_POSTED.equals(status);
    }

    public boolean isVoid() {
        return STATUS_VOID.equals(status);
    }
}
