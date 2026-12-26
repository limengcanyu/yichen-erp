package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 材料成本差异期末分摊单（M105，设计见 {@code docs/price-diff-alloc-design.md}）。
 *
 * <p>一张单 = 一个期间的一次分摊：把 {@code 1404 材料成本差异} 截至期末的余额，按「本期存货被消耗的比例」
 * 切一刀转进 {@code 6401 主营业务成本}，剩下的继续留在 1404（它代表在库那部分价差）。
 *
 * <p>{@code status} / {@code remark} / {@code docNo} 来自 {@link BaseEntity}，这里不重复声明
 * （重复声明会与父类字段冲突，MyBatis-Plus 直接启动失败）。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_price_diff_alloc")
public class FinPriceDiffAlloc extends BaseEntity {

    /** 已分摊（一期最多一张，见 DDL 的部分唯一索引） */
    public static final String STATUS_APPLIED = "APPLIED";
    /** 已反做 */
    public static final String STATUS_REVERSED = "REVERSED";

    /** 期间 yyyy-MM */
    private String period;
    private LocalDate fromDate;
    /** 期末日（下月 1 日 − 1 天），结转凭证的日期 */
    private LocalDate toDate;
    /** 分摊前 1404 截至期末余额，借方（超支）为正、贷方（节约）为负 */
    private BigDecimal diffBalance;
    /** 期初存货净额（1403+1405+1406+1408） */
    private BigDecimal openingStock;
    /** 本期存货借方发生额 */
    private BigDecimal stockDebit;
    /** 本期存货贷方发生额 */
    private BigDecimal stockCredit;
    /** 已消耗比 = stockCredit / (openingStock + stockDebit)，clamp 到 [0,1] */
    private BigDecimal allocRate;
    /** 结转额 = diffBalance × allocRate（正=超支转成本，负=节约冲成本） */
    private BigDecimal allocAmount;
    private Long voucherId;
    private Long reversedVoucherId;
    /** 反做日期：反做时原期间可能已关账，红冲落在当天 */
    private LocalDate reversedDate;
}
