package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 存货跌价准备计提单（M73，一期间一单）。
 * <p>设计见 {@code docs/inventory-impairment-design.md}。四条最容易被改坏的口径：
 * <ol>
 *   <li><b>账面成本走「流水累计净额」（D1）</b>，与总账 1405 同源；不是 {@code inv_stock.quantity × cost_price}。
 *       后者是台账口径（M72 库龄用），两者真机差约 896 元，混用会造出「总账里不存在的账面价值」。</li>
 *   <li><b>逐物料 max(0, cost − nrv)（D3）</b>，盈利物料不抵亏损物料。</li>
 *   <li><b>delta = required − previous（D6）</b>：>0 计提、<0 转回、=0 <b>不出凭证</b>（0 金额会被 FinanceService.post 拒）。</li>
 *   <li><b>previousProvision 是生成时快照</b>：记账前要重新取 1471 余额比对，不一致说明期间内有人手工调过账，必须重新生成。</li>
 * </ol>
 * <p>一张期间一张有效单靠 {@code uk_fin_impairment_period} 部分唯一索引（{@code status <> 'CLOSED'}），
 * 不能靠「先查后插」——并发下两个请求会同时通过检查（坑 25 / 52）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_inventory_impairment")
public class FinInventoryImpairment extends BaseEntity {

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_POSTED = "POSTED";
    public static final String STATUS_CLOSED = "CLOSED";

    /** 会计期间 yyyy-MM */
    private String period;
    /** 期末日（该期间最后一天），必须 <= 今天（D10） */
    private LocalDate asOfDate;
    /** 期末账面成本合计（流水累计净额） */
    private BigDecimal totalCostAmount;
    /** 可变现净值合计 = Σ nrv_price × qty */
    private BigDecimal totalNrvAmount;
    /** 应有余额 = Σ 逐物料 max(0, cost − nrv) */
    private BigDecimal requiredProvision;
    /** 生成时快照的 1471 贷方余额（正数） */
    private BigDecimal previousProvision;
    /** 差额 = required − previous */
    private BigDecimal deltaAmount;
    /** 参与计提的物料行数 */
    private Integer itemCount;
    /** 取不到估计售价被跳过的物料数（D5） */
    private Integer skippedCount;
    private Long voucherId;
    private String voucherNo;
    private Long postedBy;
    private LocalDateTime postedTime;
}
