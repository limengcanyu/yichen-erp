package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 委外退料单头（M60）：借 1405 / 贷 1408 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract_return")
public class PurSubcontractReturn extends BaseEntity {

    private Long subcontractId;
    private LocalDate returnDate;
    private BigDecimal totalCostAmount;
    private String voucherNo;
    private Long voucherId;
}
