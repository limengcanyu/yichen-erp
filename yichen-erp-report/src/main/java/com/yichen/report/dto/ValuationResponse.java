package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 结存估值表响应，含与存货科目（1405）的对账。
 *
 * <p>对账恒等式：{@code variance = glAmount − openingGlAmount − totalAmount}
 * <ul>
 *   <li>{@code glAmount}：1405 截至 asOf 的总账余额（只算 POSTED 凭证）</li>
 *   <li>{@code openingGlAmount}：OPENING 期初凭证里 1405 的净额——期初余额是凭证不是库存变动，
 *       不单列这一项，任何录过期初的账套都会永远显示「不平」</li>
 *   <li>{@code totalAmount}：流水回放出来的结存金额合计</li>
 * </ul>
 * 不平照实返回 {@code balanced=false}，不抛异常。
 */
@Data
public class ValuationResponse {

    private java.time.LocalDate asOf;

    private List<ValuationRow> rows;

    /** 有结存的物料数（去重） */
    private Integer materialCount;

    /** 明细行数（物料 × 仓库 × 批次） */
    private Integer lineCount;

    private BigDecimal totalQty;
    /** 结存金额合计（全部流水的净额） */
    private BigDecimal totalAmount;

    /** 其中已经进总账的部分（采购入库 / 销售出库 / 成本重估） */
    private BigDecimal bookedAmount;
    /**
     * 其中<b>不记账</b>的部分（M56）：调拨一对 + 六种库存状态转移。
     *
     * <p>它们在同一物料上成对 ±、净额恒 0（搬仓库、换质量状态都不改变存货总额），
     * SAP 的 311/312、321/322 同样不产生 FI 凭证。单列成桶而不是并进 {@code unbookedAmount}，
     * 否则报表会永久挂着一笔结构性假缺口。
     */
    private BigDecimal neutralAmount;

    /** 其中应记而未记的部分（含尚未登记记账口径的新类型） */
    private BigDecimal unbookedAmount;

    /** 结存金额里属于库存期初的部分（M54）：既不进 bookedAmount，也不算未记账 */
    private BigDecimal openingInvAmount;

    /** 1405 库存商品截至 asOf 的总账余额 */
    private BigDecimal glAmount;
    /** 期初凭证（OPENING）里 1405 的净额 */
    private BigDecimal openingGlAmount;
    /** 全口径差异：glAmount − openingGlAmount − totalAmount（含未记账业务，必然非 0） */
    private BigDecimal variance;
    /** 真正要对账的差异：glAmount − openingGlAmount − bookedAmount */
    private BigDecimal bookedVariance;
    /** 以 bookedVariance 判定：是否为 0 */
    private boolean balanced;

    private String note;
}
