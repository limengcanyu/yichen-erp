package com.yichen.purchase.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外加工单头（M60）：我方供料 → 供应商加工 → 收回成品付加工费。
 *
 * <p>一张单一个供应商、一个仓库；成品行下挂组件行。发料/收货/退料都是它的子单据，
 * 账务见 docs/subcontracting-design.md §3 D3。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("pur_subcontract")
public class PurSubcontract extends BaseEntity {

    private Long supplierId;
    private Long warehouseId;
    private LocalDate subcontractDate;
    /** 加工费合计 = Σ(数量 × 单价) */
    private BigDecimal totalProcessingAmount;
    private Long auditorId;
    private LocalDateTime auditTime;
    private String rejectReason;

    /** 外部单号：MES 工单号（WOxxxx）；手工开单为空（M118） */
    private String externalNo;
    /** 来源类型：MES_WO（MES 工单工序委外）（M118） */
    private String sourceType;
    /** 来源定位：MES 工序序号（如 030），与 externalNo 组成业务键（M118） */
    private String sourceRef;

    /** 列表/详情回填（不落库） */
    @TableField(exist = false)
    private String supplierName;
    @TableField(exist = false)
    private String warehouseName;
    @TableField(exist = false)
    private List<PurSubcontractItem> items = new ArrayList<>();
    /** 关单提示（料未收回/未退料时给出，不拦关单） */
    @TableField(exist = false)
    private String closeNotice;
    /** 列表展示：首行成品「编码 名称 × 数量」，多行时带「等 N 项」 */
    @TableField(exist = false)
    private String itemSummary;
}
