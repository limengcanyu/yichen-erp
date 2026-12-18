package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 产成品成本重估单（M22-B，对标 SAP MR22 物料重估 / 用友成本调整单）。
 *
 * <p>只调金额不调数量：M22-A 让 MES 完工入库按工单材料成本定价，但成本没算出来时
 * 只能按默认价入账；事后成本补齐时用这张单把已入库的成品金额纠正过来。
 *
 * <p>口径（详见 {@code docs/finished-goods-cost-revaluation-design.md}）：
 * <ul>
 *   <li>新单价 = 目标总成本（材料 + 人工 + 制造费用）/ 原入库数量；</li>
 *   <li>差额 = (新单价 − 旧单价) × <b>在手量</b>：已出库部分的成本已经结转，不追溯；</li>
 *   <li>原入库流水不改，调整另记一条 {@code COST_ADJ} 流水（quantity 0，cost_amount 差额）。</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_cost_adjust")
public class InvCostAdjust extends BaseEntity {
    /** MES 工单号，等于原入库流水的 biz_no */
    private String workOrderNo;
    private Long materialId;
    private Long warehouseId;
    private String batchNo;
    /** 原入库数量（新单价的分母） */
    private BigDecimal quantity;
    /** 目标总成本（材料 + 人工 + 制造费用）：新单价 = 本值 / 原入库数量 */
    private BigDecimal targetAmount;
    /** 材料成本明细：仅留痕，不参与差额计算（老调用方未传分项时为空） */
    private BigDecimal materialCostAmount;
    /** 人工成本明细：仅留痕 */
    private BigDecimal laborCostAmount;
    /** 制造费用明细：仅留痕 */
    private BigDecimal overheadCostAmount;
    /** 重估时的在手量（差额的乘数） */
    private BigDecimal revaluedQty;
    /** 本单已离开库存的数量（入库量 − 在手量），已实现差异的乘数 */
    private BigDecimal realizedQty;
    /** 已实现差异 = (新单价 − 原入库单价) × 已出库数量，进 6401；不改历史出库流水 */
    private BigDecimal realizedDiffAmount;
    private BigDecimal oldPrice;
    private BigDecimal newPrice;
    private BigDecimal oldAmount;
    private BigDecimal newAmount;
    /** 在手金额差额，可正可负 */
    private BigDecimal diffAmount;
    /** 对应 inv_transaction 的调整流水 id */
    private Long transId;
    /** ADJUSTED 已重估 / SKIPPED 差额过小未动账 */
    private String status;
}
