package com.yichen.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;

/**
 * 批次档案（对标 SAP MCH1 / Odoo stock.lot）
 *
 * <p>批次属性主数据；数量事实仍只在 inv_stock / inv_transaction，两套事实不互校。
 * 唯一键是「物料 + 批次号」，不同物料可以有相同批号；DEFAULT 桶不建档。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_batch")
public class BaseBatch extends BaseEntity {

    private Long materialId;

    /** 批次号，与 materialId 组合唯一 */
    private String batchNo;

    /** 供应商批号（SAP LICHA） */
    private String supplierBatchNo;

    /** 生产日期（SAP HSDAT） */
    private LocalDate productionDate;

    /** 失效日期（SAP VFDAT），FEFO 按此排序 */
    private LocalDate expiryDate;

    /** 保质期天数：只给生产日期时据此推算失效日期 */
    private Integer shelfLifeDays;

    /** 检验状态：NONE/PENDING/PASSED/FAILED */
    private String inspectionStatus;

    /** 首次建档来源：PURCHASE/PRODUCTION/ADJUST/MANUAL */
    private String sourceType;

    /** 首次建档来源单号（可读，不做外键） */
    private String sourceDocNo;

    /** ACTIVE 可用 / FROZEN 冻结（EXPIRED 由失效日期实时计算，不落库） */
    private String status;
}
