package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;

/**
 * 存货跌价计提明细（M73，逐物料一行，跨仓跨批合计）。
 * <p>分组键是 {@code material_id} 而不是 {@code material_code}（D16）：编码可以改，id 稳定；
 * 展示用的 code/name/unit/category 是<b>生成时快照</b>，历史单据不因主数据改名而变化。
 * <p>{@code qty} 是全桶数量（含 UNRESTRICTED/QC/BLOCKED），{@code unrestrictedQty} 只作展示（D2）。
 * <p>{@code priceSource} 必须如实记录估计售价的来源（D5）——一个 100 元的价来自「主数据」还是
 * 「去年一笔尾单」，跌价结论的可信度完全不同，财务要看得见。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_inventory_impairment_item")
public class FinInventoryImpairmentItem extends BaseEntity {

    /** 售价来源（D5 四级取价链） */
    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_SALE_PRICE = "SALE_PRICE";
    public static final String SOURCE_DEAL_AVG = "DEAL_AVG";
    public static final String SOURCE_DEAL_LAST = "DEAL_LAST";

    private Long impairmentId;
    private Long materialId;
    private String materialCode;
    private String materialName;
    private String unit;
    private String category;
    /** 期末结存数量（全桶） */
    private BigDecimal qty;
    /** 非限制量，仅展示 */
    private BigDecimal unrestrictedQty;
    /** 账面成本（流水累计净额，与 1405 同源） */
    private BigDecimal costAmount;
    /** 单位成本 = cost_amount / qty */
    private BigDecimal costPrice;
    /** 估计售价（单价）：默认来自主数据/历史成交，DRAFT 下可手工覆盖 */
    private BigDecimal estimatedPrice;
    /** MANUAL / SALE_PRICE / DEAL_AVG / DEAL_LAST */
    private String priceSource;
    /** 单位销售费用 */
    private BigDecimal sellingExpense;
    /** 单位相关税费 */
    private BigDecimal taxAmount;
    /** 单位至完工估计成本 */
    private BigDecimal furtherCost;
    /** NRV 单价 = 估计售价 − 三项费用 */
    private BigDecimal nrvPrice;
    /** NRV 总额 = nrv_price × qty */
    private BigDecimal nrvAmount;
    /** 应计提 = max(0, cost − nrv)，不出现负数 */
    private BigDecimal impairmentAmount;
}
