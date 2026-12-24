package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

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
    /** 批次号（M16，可选）：空表示未指定批次，落 DEFAULT 桶；与 MES 侧同名字段必须一一对应 */
    private String batchNo;
    /** 供应商批号（M16-C，入库可选）：落到批次档案 */
    private String supplierBatchNo;
    /** 生产日期（M16-C，入库可选）：与保质期一起决定失效日期 */
    private LocalDate productionDate;
    /** 失效日期（M16-C，入库可选）：决定 FEFO 顺序与过期后能否出库 */
    private LocalDate expiryDate;
    /** 保质期天数（M17，入库可选）：不传则取物料主数据；与生产日期一起推算失效日期 */
    private Integer shelfLifeDays;
    /** 序列号清单（M65，可选）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用，个数必须等于 quantity */
    private String serialNos;
    /** 出库分配策略（M16-C，出库可选）：FIFO（默认）/ FEFO 先到期先出 */
    private String strategy;
    /** 数量（正数） */
    private BigDecimal quantity;
    /** 入库成本单价（入库必填或沿用物料采购价；出库忽略） */
    private BigDecimal price;
    /**
     * 生产订单材料成本净额（M22-A，入库可选）：MES 工单归集的实际耗用金额（总额，不是单价）。
     * 有值时 ERP 自己除数量算单价；与 price 同时传以 price 为准。
     */
    private BigDecimal materialCostAmount;
    /**
     * 工单人工成本总额（M22-C，入库可选）。与 materialCostAmount 一起构成成品的制造成本，
     * ERP 按「（材料 + 人工 + 费用）/ 数量」定价；三项任一有值即视为工单成本定价。
     */
    private BigDecimal laborCostAmount;
    /** 工单制造费用总额（M22-C，入库可选）：按人工成本附加率在 MES 侧算出，ERP 只入账不再分摊 */
    private BigDecimal overheadCostAmount;
    /**
     * 工单累计报工工时（分钟，M59-A，入库可选）。
     *
     * <p>MES 从 M22-C-1 起就一直在推这个字段，ERP 侧因为没有对应属性被 Jackson 静默丢弃（多余字段不报错）。
     * M59-A 落库后，制造费用可以按「工时」标准分摊（用友/金蝶都支持按工时分配）。
     */
    private Integer laborMinutes;
    /** 本次入库冲销的原出库业务单号（退料/红冲用），有值时按原出库成本入账 */
    private String sourceBizNo;
    /** 外部业务单号（工单号/领料单号），写入库存流水 biz_no */
    private String externalNo;
    /** 质量结论（入库用，可选）：QUALIFIED 合格 / CONCESSION 让步接收 / UNQUALIFIED 不合格 / UNINSPECTED 未检验 */
    private String qualityStatus;
    /** 来源系统检验单号（入库用，可选） */
    private String inspectionNo;
    /** 备注 */
    private String remark;
}
