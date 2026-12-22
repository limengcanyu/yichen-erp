package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 账龄汇总表的一行（一个往来单位的四档分布）。
 * <p>四档金额之和恒等于 {@link #outstanding}（M50 口径⑥，测试锁死）。
 */
@Data
public class AgingPartnerRow {

    private Long partnerId;
    private String partnerCode;
    private String partnerName;

    /** 账龄 0~30 天 */
    private BigDecimal bucket0To30 = BigDecimal.ZERO;
    /** 账龄 31~60 天 */
    private BigDecimal bucket31To60 = BigDecimal.ZERO;
    /** 账龄 61~90 天 */
    private BigDecimal bucket61To90 = BigDecimal.ZERO;
    /** 账龄 90 天以上 */
    private BigDecimal bucketOver90 = BigDecimal.ZERO;

    /** 未结合计（asOf 时点） */
    private BigDecimal outstanding = BigDecimal.ZERO;
    /** 其中逾期金额（asOf 超过到期日的部分） */
    private BigDecimal overdueAmount = BigDecimal.ZERO;
    /** 最长逾期天数（全部未逾期时为 0，不是 null） */
    private int maxOverdueDays;
    /** 未结单据张数 */
    private int openCount;
}
