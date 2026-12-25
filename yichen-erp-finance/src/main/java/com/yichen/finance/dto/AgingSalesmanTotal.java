package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 按业务员账龄的合计行（M84）。
 *
 * <p><b>为什么不复用 {@link AgingTotal}</b>：那个类第 8 个字段是 {@code int partnerCount}
 * （基本类型，填不了 null）。按业务员时它只剩两种写法——塞进「业务员数」或填 0，
 * 前者字段名说谎（坑 153），后者是假数字（坑 45/60）。改 {@code int} 成 {@code Integer}
 * 又要动一个被 ArapAgingTest / M83 对账单 / 前端账龄表三处依赖的类。
 * 宁可多一个 10 行的 DTO，不动被锁住的类；分档与汇总的算法仍共用同一份代码。
 *
 * <p>口径同 {@link AgingTotal}：<b>当前筛选结果的合计</b>，被过滤掉的行不计入（M50 口径⑧）。
 */
@Data
public class AgingSalesmanTotal {
    private BigDecimal bucket0To30 = BigDecimal.ZERO;
    private BigDecimal bucket31To60 = BigDecimal.ZERO;
    private BigDecimal bucket61To90 = BigDecimal.ZERO;
    private BigDecimal bucketOver90 = BigDecimal.ZERO;
    private BigDecimal outstanding = BigDecimal.ZERO;
    private BigDecimal overdueAmount = BigDecimal.ZERO;
    private int openCount;
    /** 业务员数（不含「未分派」那一行） */
    private int salesmanCount;
}
