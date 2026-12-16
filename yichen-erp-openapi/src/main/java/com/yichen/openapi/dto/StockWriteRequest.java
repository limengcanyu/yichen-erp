package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 开放平台库存写请求（MES 工单完工入库 / 委外领料出库）。
 * idempotencyKey 在请求体内，天然被签名覆盖；同一 key 重复提交不会重复变动库存。
 */
@Data
public class StockWriteRequest {
    /** 业务幂等键，如工单号+工序，长度 4-128 */
    private String idempotencyKey;
    /** 物料 ID */
    private Long materialId;
    /** 仓库 ID */
    private Long warehouseId;
    /** 数量（正数） */
    private BigDecimal quantity;
    /** 入库成本单价（入库必填或沿用物料采购价；出库忽略） */
    private BigDecimal price;
    /** 本次入库冲销的原出库业务单号（退料/红冲用），有值时按原出库成本入账 */
    private String sourceBizNo;
    /** 外部业务单号（工单号/领料单号），写入库存流水 biz_no */
    private String externalNo;
    /** 备注 */
    private String remark;
}
