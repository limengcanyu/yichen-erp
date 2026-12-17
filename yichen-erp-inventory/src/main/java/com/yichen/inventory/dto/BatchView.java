package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 批次档案 + 结存（M16-C 列表视图）
 *
 * <p>档案属性来自 base_batch，数量来自 inv_stock；两者是两套事实，
 * 历史批次（M16-A/B 期间产生）可能「有台账无档案」，列表里按未建档展示，不报错。
 */
@Data
public class BatchView {

    private Long id;
    private String docNo;
    private String batchNo;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;

    private String supplierBatchNo;
    private LocalDate productionDate;
    private LocalDate expiryDate;
    private Integer shelfLifeDays;
    private String inspectionStatus;
    /** 有效状态：ACTIVE / FROZEN / EXPIRED（过期由失效日期实时计算） */
    private String status;
    private String sourceType;
    private String sourceDocNo;
    private String remark;

    /** 剩余有效天数：无效期为空；已过期为负数 */
    private Long remainingDays;
    private Boolean expired;
    private Boolean nearExpiry;

    /** 结存（跨仓汇总）：quantity 非限制、qcQty 质检、blockedQty 冻结、costAmount 结存金额 */
    private BigDecimal qty = BigDecimal.ZERO;
    private BigDecimal qcQty = BigDecimal.ZERO;
    private BigDecimal blockedQty = BigDecimal.ZERO;
    private BigDecimal costAmount = BigDecimal.ZERO;
    /** 是否有台账行（false = 有档案但库房从未收到过这批货） */
    private Boolean hasStock = false;
}
