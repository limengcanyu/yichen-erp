package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 账龄汇总表合计行。
 * <p><b>口径（M50 口径⑧）</b>：本合计是「当前筛选结果的合计」，
 * 被 keyword / minOutstanding / onlyOverdue 过滤掉的行<b>不计入</b>——
 * 用户拿它跟自己看到的表格对数，必须能对上（与 M40「汇总一律全量」相反，别按坑 41 改）。
 */
@Data
public class AgingTotal {
    private BigDecimal bucket0To30 = BigDecimal.ZERO;
    private BigDecimal bucket31To60 = BigDecimal.ZERO;
    private BigDecimal bucket61To90 = BigDecimal.ZERO;
    private BigDecimal bucketOver90 = BigDecimal.ZERO;
    private BigDecimal outstanding = BigDecimal.ZERO;
    private BigDecimal overdueAmount = BigDecimal.ZERO;
    private int openCount;
    private int partnerCount;
}
