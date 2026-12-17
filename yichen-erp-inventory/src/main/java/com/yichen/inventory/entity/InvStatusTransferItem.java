package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 库存状态转移单明细
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_status_transfer_item")
public class InvStatusTransferItem extends BaseEntity {
    private Long transferId;
    private Integer lineNo;
    private Long materialId;
    private Long warehouseId;
    /** 批次（M16），空/未填按 DEFAULT；同一物料仓库不同批次分行 */
    private String batchNo;
    private BigDecimal quantity;

    /** 明细行状态（与其它明细表一致，NORMAL） */
    private String rowStatus;

    /** 展示用：物料编码/名称、源状态现有数量（不落库） */
    @TableField(exist = false)
    private String materialCode;
    @TableField(exist = false)
    private String materialName;
    @TableField(exist = false)
    private String warehouseName;
    @TableField(exist = false)
    private BigDecimal sourceQty;
}
