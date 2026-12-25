package com.yichen.finance.dto;

import lombok.Data;

import java.time.LocalDate;

/**
 * 修改催收记录请求（M85）。
 *
 * <p>只有四个描述性字段：写错了可以改。
 * {@code collectDate} / {@code method} / {@code promiseDate} / {@code promiseAmount} 不在这里——
 * 它们是事实，改了会让「上次催收是哪天」「客户答应过什么」漂移；要调整就新增一条记录（客户改口是新的沟通）。
 * 即使前端多送了别的字段也会被忽略（不报错），见设计 D6/§5.3。
 */
@Data
public class CollectionUpdateRequest {
    private String contact;
    private String content;
    private LocalDate nextFollowDate;
    private String remark;
}
