package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 委外发料单头（M60）：借 1408 委外加工物资 / 贷 1405 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract_issue")
public class PurSubcontractIssue extends BaseEntity {

    private Long subcontractId;
    /** 对方系统单号（M124）：MES 领料单号，用于成本回填与跨系统对账；直采发料时为空 */
    private String externalNo;
    private LocalDate issueDate;
    private BigDecimal totalCostAmount;
    private String voucherNo;
    private Long voucherId;
}
