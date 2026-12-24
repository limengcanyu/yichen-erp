package com.yichen.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDate;

/**
 * 序列号档案（M65，对标 SAP 序列号 / Odoo stock.lot 的 serial 用法）
 *
 * <p>只存<b>固有属性</b>；「在哪、在不在库、卖给谁」一律从 inv_stock + inv_transaction 派生
 * （坑 63：当前状态字段与历史事实并存一定会漂移，所以干脆不存）。
 * 序列号同时就是该件在 inv_stock / inv_transaction 里的 batch_no（数量恒为 1 的桶）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_serial")
public class BaseSerial extends BaseEntity {

    private Long materialId;

    /** 序列号，同时作为该件的批次桶名 */
    private String serialNo;

    /** 父批次（一期只读，不由单据写入） */
    private String batchNo;

    private LocalDate productionDate;

    /** 保修到期（一期只存不建流程） */
    private LocalDate warrantyEnd;

    /** NONE / PENDING / PASSED / FAILED（FAILED 会自动冻结，见 SerialService#judgeInspection） */
    private String inspectionStatus;

    /** 检验结论说明（FAILED 必填，拼进冻结原因） */
    private String inspectionNote;

    /** 检验结论最后判定时间 */
    private java.time.LocalDateTime inspectionAt;

    /** PURCHASE / PRODUCTION / ADJUST / MANUAL */
    private String sourceType;

    private String sourceDocNo;

    /** ACTIVE / FROZEN（人为冻结；在库与已出货由流水派生） */
    private String status;

    /** 当前状态的说明：冻结原因 / 解冻原因（只保留最近一次，M68） */
    private String statusReason;

    /** 状态最后一次变化时间（M68） */
    private java.time.LocalDateTime statusChangedAt;

    /** 派生：当前在库数量（跨仓合计），不落库 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private java.math.BigDecimal onHandQty;

    /** 派生：有量的仓库（第一个），不落库 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private Long warehouseId;

    /** 派生：物料编码/名称，不落库 */
    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String materialCode;

    @com.baomidou.mybatisplus.annotation.TableField(exist = false)
    private String materialName;
}
