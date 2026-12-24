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
     * 追踪方式（M65，对标 SAP MARC-XCHPF / MARC-SERNP，Odoo product.template.tracking）：
     * {@code NONE} 不追踪（落 DEFAULT 桶）/ {@code LOT} 按批次（base_batch）/ {@code SERIAL} 按序列号（单件）。
     *
     * <p>只约束新建单据，不改历史库存：把一个已有批次库存的物料改成 SERIAL 需要人工把批次拆成件。
     */
    private String tracking;
}
