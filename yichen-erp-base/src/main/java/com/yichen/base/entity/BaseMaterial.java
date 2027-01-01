package com.yichen.base.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 物料
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("base_material")
public class BaseMaterial extends BaseEntity {
    private String code;
    private String name;
    private String category;
    private String unit;
    private String spec;
    private BigDecimal purchasePrice;
    private BigDecimal salePrice;

    /**
     * 默认税率（M144，增值税一期）：{@code 0.1300} = 13%，{@code null} = 未维护（按 0 处理）。
     *
     * <p>只作为<b>单据行的默认值</b>：订单行会把它快照下来，入库/退货一律读快照，
     * 所以事后改物料税率不会让历史单据的税额对不上（同 M135 协议价快照的思路）。</p>
     */
    private BigDecimal taxRate;

    /** 默认供应商：请购单按默认供应商自动转采购订单时使用 */
    private Long defaultSupplierId;

    /** 采购提前期（天）：下单时据此推算预计到货日，0/空 = 不推算 */
    private Integer leadTimeDays;

    /** 保质期天数（SAP MHDHB）：入库只给生产日期时据此推算失效日期，0/空 = 不按效期管控 */
    private Integer shelfLifeDays;

    /**
     * 安全库存（SAP MARC-EISBE）：MES 侧 MRP 净需求按「毛需求 + 安全库存 − 供给」计算。
     *
     * <p>真值只在 ERP，MES 通过物料增量同步落只读镜像；DDL 为 {@code NOT NULL DEFAULT 0}，
     * 所以不存在「未知」语义（0 = 不设安全库存）。
     */
    private BigDecimal safetyStock;

    /**
     * 最小起订量（M114，对标 SAP MARC-MINBM / Odoo reordering rule 的 min qty）：建议采购量不得低于此值。
     *
     * <p>{@code 0} = 不设下限。与 {@link #orderMultiple} 的取整顺序**固定为「先取整、再抬到 MOQ」**——
     * 抬到 MOQ 之后再取整会越过一个步长（MOQ=500、倍数=300、需求=37：先取整得 500，先抬 MOQ 得 600）。
     */
    private BigDecimal minOrderQty;

    /**
     * 整箱/整托倍数（M114，对标 SAP MARC-BSTRF rounding value）：建议采购量向上取整到该倍数。
     *
     * <p>{@code 0} = 不取整。只是「建议依据」，采购单可以填任意数量（紧急小批量、样品单是真实场景），
     * 不给采购单加硬校验（设计 §3 D6）。
     */
    private BigDecimal orderMultiple;

    /**
     * 最小生产量（M117，对标 SAP MARC-MINLOS 最小批量）：MES 自制件的建议开工量不得低于此值。
     *
     * <p>{@code 0} = 不设下限。<b>与 {@link #minOrderQty} 是两件事</b>：起订量是供应商侧约束、
     * 最小生产量是产线侧约束，两者常差一个数量级（起订 500 / 生产 20）；同一物料会因「有没有
     * 生效 BOM」在自制与采购之间切换归类，合并成一个字段会让改一边就改坏另一边。
     */
    private BigDecimal minProductionQty;

    /**
     * 生产舍入倍数（M117，对标 SAP MARC-LOSFX 舍入值）：建议开工量向上取整到该倍数。
     *
     * <p>{@code 0} = 不取整。取整顺序**固定为「先舍入、再抬到最小生产量」**——先抬后舍入会越过一个
     * 步长（最小 60、舍入 10、需求 37：正序 60，反序 70）。与 {@link #minOrderQty}/{@link #orderMultiple}
     * 的采购侧顺序完全一致。
     */
    private BigDecimal productionRounding;

    /**
     * 追踪方式（M65，对标 SAP MARC-XCHPF / MARC-SERNP，Odoo product.template.tracking）：
     * {@code NONE} 不追踪（落 DEFAULT 桶）/ {@code LOT} 按批次（base_batch）/ {@code SERIAL} 按序列号（单件）。
     *
     * <p>只约束新建单据，不改历史库存：把一个已有批次库存的物料改成 SERIAL 需要人工把批次拆成件。
     */
    private String tracking;
}
