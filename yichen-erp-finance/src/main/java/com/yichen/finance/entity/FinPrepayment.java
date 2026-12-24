package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 预付款单（M64）：付给供应商、但当时还没有应付可挂的一笔钱。
 * <p>登记即记账（借 1123 预付账款 / 贷 1001|1002），之后可分批冲抵该供应商的应付
 * （冲抵走 {@code fin_settlement}，method=PREPAY）。口径见 docs/prepayment-design.md。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_prepayment")
public class FinPrepayment extends BaseEntity {

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_PARTIAL = "PARTIAL";
    public static final String STATUS_CLOSED = "CLOSED";
    public static final String STATUS_VOID = "VOID";

    /** 冲抵时写进 fin_settlement.method 的值（只由 PrepaymentService 内部使用） */
    public static final String METHOD_PREPAY = "PREPAY";

    private Long supplierId;
    private LocalDate prepayDate;
    private BigDecimal amount;
    /** 已冲抵（当前值）：只回答「还能冲多少」，时点口径走 fin_settlement（D4） */
    private BigDecimal appliedAmount;
    private String method;
    /** 来源单据（本期只写 SUBCONTRACT）：只做追溯与筛选，不约束冲抵对象（D7） */
    private String bizType;
    private Long bizId;
    /** 冗余的来源单号（模块不互相依赖，不反查 purchase 表） */
    private String bizNo;

    /** 展示字段：供应商名（服务层回填），不落库 */
    @TableField(exist = false)
    private String supplierName;

    /** 未冲抵余额 = 金额 − 已冲抵（可能为 0，不会为负：冲抵由 D6 卡住） */
    public BigDecimal unappliedAmount() {
        BigDecimal total = amount == null ? BigDecimal.ZERO : amount;
        BigDecimal applied = appliedAmount == null ? BigDecimal.ZERO : appliedAmount;
        return total.subtract(applied);
    }

    /** 派生判断，不参与 JSON 序列化（否则响应里多一个 active 字段） */
    @JsonIgnore
    public boolean isActive() {
        return !STATUS_VOID.equals(getStatus());
    }
}
