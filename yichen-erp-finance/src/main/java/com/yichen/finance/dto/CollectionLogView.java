package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 一条催收记录（含算出来的承诺状态），M85。
 *
 * <p>{@link #promiseStatus} 与 {@link #promiseDays} <b>不落库</b>，每次读取按核销流水现算
 * （设计 D2）。所以同一条记录在不同时间被查，状态会自己变——这正是要的：
 * 承诺日收到钱就变「已兑现」，那笔核销作废了又会退回「已违约」。
 */
@Data
public class CollectionLogView {

    /** 承诺状态：未做承诺 */
    public static final String PROMISE_NONE = "NONE";
    /** 承诺状态：未到期（承诺日当天也算未到期，当天早上不该判违约） */
    public static final String PROMISE_PENDING = "PENDING";
    /** 承诺状态：已兑现 */
    public static final String PROMISE_KEPT = "KEPT";
    /** 承诺状态：已违约（承诺日过了仍未收足） */
    public static final String PROMISE_BROKEN = "BROKEN";

    private Long id;
    private Long receivableId;
    /** 回填：应收单号，便于跨单查看时不认错单 */
    private String receivableDocNo;
    private Long customerId;
    /** 回填 */
    private String customerName;

    private LocalDate collectDate;
    private String method;
    /** 方式中文名，前端直接用，不在两端各维护一份字典 */
    private String methodLabel;
    private String contact;
    private String content;

    private LocalDate promiseDate;
    private BigDecimal promiseAmount;
    /** NONE / PENDING / KEPT / BROKEN */
    private String promiseStatus;
    /** PENDING=还剩几天（含 0）；BROKEN=已过期几天；KEPT/NONE=null */
    private Integer promiseDays;

    private LocalDate nextFollowDate;

    /** 催收人 = 记录创建人（不另设 collector_id，见 D11） */
    private Long collectorId;
    private String collectorName;

    private String remark;
    private LocalDateTime createdTime;
}
