package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 采购退货单头（M43）
 *
 * <p>一张单只有一个供应商、一个仓库；行必须引用原入库行。审核时反向做入库的四件事：
 * 减库存（PUR_RET）/ 回写入库行已退量 / 回减订单行已收量 / 出凭证并冲减应付。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("purchase_return")
public class PurchaseReturn extends BaseEntity {

    private Long supplierId;
    private Long warehouseId;
    private LocalDate returnDate;
    /** 退货原因：QUALITY / OVER_DELIVERY / WRONG_ITEM / PRICE / OTHER */
    private String returnReason;
    private BigDecimal totalQty;
    private BigDecimal totalAmount;
    private Long auditorId;
    private LocalDateTime auditTime;
    private String rejectReason;

    /** 列表/详情回填（不落库） */
    @TableField(exist = false)
    private String supplierName;
    @TableField(exist = false)
    private String warehouseName;
    /** 来源入库单号集合，列表用逗号拼接展示 */
    @TableField(exist = false)
    private List<String> receiveDocNos;
}
