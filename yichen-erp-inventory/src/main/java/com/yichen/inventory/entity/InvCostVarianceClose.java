package com.yichen.inventory.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 生产成本差异期末结转批次（M87）：把 5002 截至期末的余额按完工入库批次摊回 1405 / 6401。
 *
 * <p>一个期间只允许一张 {@code APPLIED}（设计 D8）：再结必须先反做——多次累加会让
 * 「5002 还剩多少」说不清，也会让批次成本与余额互相追逐（与 M59-B D18 同因）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("inv_cost_variance_close")
public class InvCostVarianceClose extends BaseEntity {
    private String period;
    /** 结转前 5002 余额：借方为正、贷方为负 */
    private BigDecimal balanceAmount;
    /** 分摊总额 = |balanceAmount| */
    private BigDecimal totalAmount;
    /** 落在在库批次的部分（改 1405） */
    private BigDecimal stockAmount;
    /** 落在已销批次的部分（进 6401） */
    private BigDecimal realizedAmount;
    private Integer candidateCount;
    /** Σ参与批次的当前成本 */
    private BigDecimal candidateCost;
    /** 凭证日期（= min(期末, 今天)，D10） */
    private LocalDate voucherDate;
    /** M127：余额含非差异（污染）时强制结转的标记；TRUE 表示这张结转单摊过不可信金额 */
    private Boolean forced;
    /** M127：强制结转的原因，{@code forced=false} 时为空 */
    private String forceReason;
}
