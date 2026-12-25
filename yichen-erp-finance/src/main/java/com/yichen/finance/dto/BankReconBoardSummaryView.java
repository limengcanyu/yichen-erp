package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 对账看板指标卡（M82）。
 *
 * <p><b>合计跟账户筛选走</b>（D8）：这些数字回答「我现在看的这个账户挂了多少」，页面内自证，
 * 不与总账对账。刻意与存货估值表「过滤只影响展示、汇总一律全量」（坑 41/64）相反——
 * 那边要跟 1405 余额对，这里不用。</p>
 *
 * <p>每个账户的账龄基准是<b>它自己最新已确认期间的期末日</b>，不同账户可能停在不同月份，
 * 不筛选时卡片是「各账户各自基准」的汇总，这是正确行为，前端副标题要写明。</p>
 */
@Data
public class BankReconBoardSummaryView {

    /** 参与统计的账户（code，升序） */
    private List<String> accounts;
    /** 当月 yyyy-MM */
    private String currentPeriod;
    /** 当月已确认的账户数 */
    private Integer confirmedCurrent;
    private Integer totalAccounts;
    /** 近 months 个月内「无对账单且期间已结束」的格数 */
    private Integer overdueCells;
    /** 近 months 个月内「已确认但自平不成立」的格数（副标题用） */
    private Integer mismatchCells;
    /** 各账户最新已确认期间的企业侧 + 银行侧未达条数之和 */
    private Integer openItemCount;
    /** 企业侧未达金额（借 + 贷，正数） */
    private BigDecimal bookOpenAmount;
    /** 银行侧未达金额（收 + 支，正数） */
    private BigDecimal bankOpenAmount;
    /** 最老的一条未达（跨账户比较 ageDays，各自基准） */
    private Oldest oldest;
    private Boolean truncated;

    @Data
    public static class Oldest {
        /** BOOK / BANK */
        private String side;
        private String docNo;
        private Integer ageDays;
        private BigDecimal amount;
    }
}
