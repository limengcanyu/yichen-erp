package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 委外收货单头（M60）：借 1405 / 贷 1408（组件）+ 贷 2202（加工费） */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract_receipt")
public class PurSubcontractReceipt extends BaseEntity {

    private Long subcontractId;
    private LocalDate receiptDate;
    private BigDecimal componentCostAmount;
    private BigDecimal processingAmount;
    private BigDecimal totalAmount;
    private String voucherNo;
    private Long voucherId;
    private Long payableId;
}
