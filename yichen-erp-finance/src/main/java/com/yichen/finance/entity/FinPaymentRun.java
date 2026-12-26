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
 * 付款批（M101）：一张单号对应**一次实际付款**。
 *
 * <p>形状被钉死为「一个供应商 + 一种付款方式 + 一天」（见 docs/payment-run-design.md D1）：
 * 一笔银行汇款不可能跨供应商，跨了出纳拿这张批核流水时说不清「这 5 万是给谁的」。
 *
 * <p><b>整批只出 1 张凭证</b>（D2）：借 2202 每张应付一行、贷 1001|1002 一行合计。
 * 逐张出凭证的替代方案会让 1002 出现 N 行贷方，而银行流水只有 1 行（M81 按金额一对一勾对）。
 * 代价是 {@code fin_settlement} 的「一次核销一张凭证」不变量分叉：带 {@code batch_id} 的行
 * 凭证归属批次，{@code ArapService.reverseSettlement} 对它们直接拒绝并要求作废整批（D4）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_payment_run")
public class FinPaymentRun extends BaseEntity {

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_POSTED = "POSTED";
    public static final String STATUS_VOID = "VOID";

    /** 单号 PW + yyyyMMdd + 3 位 */
    private String docNo;
    private Long supplierId;
    /** CASH / BANK / OTHER，整批一个（科目由 ArapService.settleSubject 决定，不写第二份映射） */
    private String method;
    private LocalDate payDate;
    private BigDecimal totalAmount;
    private Integer itemCount;
    private String status;
    private Long voucherId;
    private String voucherNo;
    private String remark;

    /** 展示字段：供应商名，page / detail 两个出口都要填（坑 58） */
    @TableField(exist = false)
    private String supplierName;

    /** 展示字段：明细行，仅 detail 返回 */
    @TableField(exist = false)
    private List<FinPaymentRunItem> items;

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
