package com.yichen.sales.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 客户信用放行单（M103）。
 *
 * <p>形状钉死为「一个客户 + 一张销售订单」（D1）：它回答的是「<b>这一单</b>先发」，
 * 不是「这个客户以后都能多欠」。命中后只跳过「额度超限」这一条，逾期阈值仍然生效（D2）。</p>
 *
 * <p>四个金额字段都是<b>建单当时的快照</b>，不随敞口实时重算——审批人要看到的是
 * 「当时超出多少」，实时值反而说不清为什么批（设计 §5④）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sal_credit_release")
public class SalesCreditRelease extends BaseEntity {

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_SUBMITTED = "SUBMITTED";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_CLOSED = "CLOSED";

    private Long customerId;
    private Long orderId;
    private String orderDocNo;
    /** 建单时「超出额度」快照 */
    private BigDecimal releaseAmount;
    /** 建单时订单金额快照 */
    private BigDecimal orderAmount;
    /** 建单时客户敞口快照 */
    private BigDecimal exposureAmount;
    /** 建单时客户额度快照 */
    private BigDecimal limitAmount;
    private String reason;
    /** 生效截止日（含当天）：读时判定，过期不落库状态（设计 Q4） */
    private LocalDate validUntil;
    private LocalDateTime approvedAt;
    private LocalDateTime closedAt;
    private String closeReason;

    /** 展示字段：已过期（派生，不落库） */
    @TableField(exist = false)
    private Boolean expired;
    /** 展示字段：真正生效（APPROVED 且未过期） */
    @TableField(exist = false)
    private Boolean effective;
    /** 展示字段：客户名称（列表回填，坑 58） */
    @TableField(exist = false)
    private String customerName;
    @TableField(exist = false)
    private String customerCode;
}
