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

    /**
     * 完工入库成本分项（M59-A）：MES 推的是「材料 + 人工 + 制造费用」三项合计，
     * 分项此前只写进 remark 文本。可空表示「没归集」，与 0 含义不同。
     */
    private BigDecimal materialCostAmount;
    private BigDecimal laborCostAmount;
    private BigDecimal overheadCostAmount;

    /** 工单累计报工工时（分钟），分费用到工时标准时用 */
    private Integer laborMinutes;

    /**
     * 来源业务单号（M59-A）：MES 退料会带原领料单号，**非空即退料**；
     * 完工入库为空。没有这一列就分不出「完工入库」和「退料」，工单成本会被虚增。
     */
    private String sourceBizNo;
}
