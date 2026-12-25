package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 账龄汇总表的一行（一个业务员的四档分布，M84）。
 *
 * <p>与 {@link AgingPartnerRow} 的区别不只是 key：这里的 key 可能为 {@code null}（未分派），
 * 而且多了业务员状态——停用的人历史账仍要算，但要能标出来。
 * <p>四档金额之和恒等于 {@link #outstanding}，与按往来单位同一套分档边界。
 */
@Data
public class AgingSalesmanRow {

    /** 业务员（sys_user.id）；{@code null} = 未分派（V80 之前的历史单） */
    private Long salesmanId;
    /** 展示名：真实姓名 → 账号 → {@code 业务员#id}；未分派时为「未分派（历史单）」 */
    private String salesmanName;
    /** ENABLED / DISABLED；未分派与已删用户为 {@code null} */
    private String salesmanStatus;

    private BigDecimal bucket0To30 = BigDecimal.ZERO;
    private BigDecimal bucket31To60 = BigDecimal.ZERO;
    private BigDecimal bucket61To90 = BigDecimal.ZERO;
    private BigDecimal bucketOver90 = BigDecimal.ZERO;

    private BigDecimal outstanding = BigDecimal.ZERO;
    private BigDecimal overdueAmount = BigDecimal.ZERO;
    private int maxOverdueDays;
    private int openCount;
}
