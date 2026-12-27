package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 批次级可用库存（M112）：MES 领料选批的第一来源。
 *
 * <p>与 {@code /inventory/stocks} 的区别：那个接口返回台账行（含 {@code DEFAULT} 桶），
 * 这个接口只回<b>真实批次桶</b>并左连批次档案属性，是「让 MES 按批号选批」用的。
 *
 * <p><b>刻意不返回 {@code DEFAULT}</b>：它的语义是「该物料在 ERP 不按批次管理」，
 * 当批次返回等于诱导下游造一个假批次（M111 的病根）。某物料在此接口无任何行，
 * 表示它应当「不选批次、由 ERP 自动按先进先出分配」。
 *
 * <p>可用量口径与库存台账完全一致：{@code quantity} 即可用量（不扣 {@code lockedQty}），
 * 因为 ERP 出库校验用的就是这个字段——两边用不同算式会出现「ERP 有货、MES 说不够」。
 */
@Data
public class OpenBatchStockView {

    private Long materialId;

    /** 物料编码：下游用它建本地批次镜像时不必再查一次主数据 */
    private String materialCode;

    private Long warehouseId;

    private String batchNo;

    /** 可用量，与库存台账 {@code inv_stock.quantity} 同口径 */
    private BigDecimal quantity = BigDecimal.ZERO;

    /** 锁定量：只作参考，不参与可用量计算 */
    private BigDecimal lockedQty = BigDecimal.ZERO;

    /** 质检库存（SAP INSME）：不算可用 */
    private BigDecimal qcQty = BigDecimal.ZERO;

    /** 冻结库存（SAP SPEME）：不算可用 */
    private BigDecimal blockedQty = BigDecimal.ZERO;

    /** 移动加权平均成本 */
    private BigDecimal costPrice = BigDecimal.ZERO;

    // ---- 以下来自批次档案 base_batch，未建档时为 null（不是错误） ----

    /** 到期日：下游按 FEFO 排序与过期提示用 */
    private LocalDate expiryDate;

    private String supplierBatchNo;

    /** 检验状态（档案口径） */
    private String inspectionStatus;

    /** 档案状态 ACTIVE / FROZEN / EXPIRED */
    private String batchStatus;

    /** 建档来源 PURCHASE / PRODUCTION / ADJUST / MANUAL */
    private String sourceType;

    /** 建档来源单号（采购入库单 / 生产入库单） */
    private String sourceDocNo;
}
