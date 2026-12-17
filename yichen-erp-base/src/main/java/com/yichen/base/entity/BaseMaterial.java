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
}
