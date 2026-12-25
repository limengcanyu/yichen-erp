package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 新增催收记录请求（M85）。
 *
 * <p>{@link #collectDate} 可以早于今天：电话是上周打的、今天才录，这是刚上线时最常见的操作。
 * 承诺上限与「当时是否已结清」都按这个日期算，不按今天（设计 D3/D5）。
 */
@Data
public class CollectionLogRequest {

    /** 必填：被催收的应收 id */
    private Long receivableId;

    /** 必填：催收发生日期 */
    private LocalDate collectDate;

    /** 必填：PHONE / VISIT / WECHAT / EMAIL / LETTER / OTHER */
    private String method;

    private String contact;
    private String content;

    /** 与 promiseAmount 必须同时有值或同时为空 */
    private LocalDate promiseDate;
    private BigDecimal promiseAmount;

    private LocalDate nextFollowDate;
    private String remark;
}
