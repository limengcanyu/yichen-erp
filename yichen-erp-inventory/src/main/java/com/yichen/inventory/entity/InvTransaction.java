package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 库存流水（每次变动留痕，正入负出）
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_transaction")
public class InvTransaction extends BaseEntity {
    private Long materialId;
    private Long warehouseId;
    private String batchNo;
    private String transType;
    private String bizType;
    private Long bizId;
    private String bizNo;
    private BigDecimal quantity;
    private BigDecimal costAmount;
    private BigDecimal balanceQty;

    /** 质量结论：QUALIFIED 合格 / CONCESSION 让步接收 / UNQUALIFIED 不合格 / UNINSPECTED 未检验 */
    private String qualityStatus;

    /** 来源系统检验单号 */
    private String inspectionNo;

    /** 本笔变动落入的库存状态：UNRESTRICTED / QC / BLOCKED */
    private String stockStatus;
    private LocalDateTime transTime;
}
