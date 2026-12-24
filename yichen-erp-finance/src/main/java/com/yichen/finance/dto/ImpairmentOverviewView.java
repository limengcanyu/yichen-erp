package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 存货跌价总览（M73）：一个期间一张卡片要看的全部数字。
 * <p>{@code deltaAmount} 是「这次记账会出多少钱的凭证」，正数计提、负数转回、0 不出凭证（D6）。
 * <p>{@code costZeroWarning} 是 D1 的诚实交代：流水口径账面成本为 0 而数量 > 0，说明记账链路有缺口
 * （MES 领料/完工、盘点/修正等历史上的未记账流水），此时「不用计提」这个结论是对的，但前提没成立，
 * 前端要引导用户去看存货估值表的「未记账」列，而不是让人以为「存货不值钱」。
 */
@Data
public class ImpairmentOverviewView {

    private String period;
    private LocalDate asOfDate;
    private String status;
    private Long docId;
    private String docNo;
    private String voucherNo;

    /** 期末账面成本合计（流水累计净额） */
    private BigDecimal totalCostAmount;
    /** 可变现净值合计 */
    private BigDecimal totalNrvAmount;
    /** 应有余额（逐物料 max(0, cost − nrv) 之和） */
    private BigDecimal requiredProvision;
    /** 已计提（1471 贷方余额） */
    private BigDecimal previousProvision;
    /** 差额：>0 计提 / <0 转回 / =0 不出凭证 */
    private BigDecimal deltaAmount;

    private Integer itemCount;
    private Integer skippedCount;
    /** 账面成本为 0 但仍有结存数量：记账链路有缺口，别把「不用提」当成结论（D1 / Q3） */
    private Boolean costZeroWarning;

    /** 取不到估计售价、未参与计提的物料（D5） */
    private List<ImpairmentSkippedView> skipped;
}
