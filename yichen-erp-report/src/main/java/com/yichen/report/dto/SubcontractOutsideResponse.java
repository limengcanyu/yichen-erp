package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 在外物资余额 + 1408 对账（M61）。
 *
 * <p><b>两个合计刻意不同口径</b>：{@code filteredOutside} 跟筛选（回答「我看到的这批占了多少」），
 * {@code totalOutside} 全量（**对账唯一口径**，回答「1408 上到底有多少是委外占的」）。
 * 与 M40「汇总一律全量」、M50「合计跟筛选」都不同——这里两种问题同时存在，必须拆成两个数（坑 41/64）。
 */
@Data
public class SubcontractOutsideResponse {

    private List<SubcontractOutsideRow> rows = new ArrayList<>();

    /** 当前筛选命中的在外合计 */
    private BigDecimal filteredOutside = BigDecimal.ZERO;
    /** 全部（不受筛影响）的在外合计 —— 与 1408 对账用这个 */
    private BigDecimal totalOutside = BigDecimal.ZERO;
    /** 1408 科目截至 asOf 的余额（借方方向） */
    private BigDecimal glBalance = BigDecimal.ZERO;
    /** 差额 = 1408 余额 − 在外合计 */
    private BigDecimal variance = BigDecimal.ZERO;
    /** 是否平（容差 0.01，按界面两位小数，坑 42） */
    private boolean balanced = true;
    /** 不平时的可能原因（黄色提示，不是报警，与 M52 间接法同一条线） */
    private List<String> reasons = new ArrayList<>();
    /** 有在外金额的单据总数（全量） */
    private long docCount;
    /** 系统里是否存在任何委外单（用于区分「空态」与「1408 有余额却无单据」） */
    private boolean anySubcontract;
}
