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
 * 销售订单头
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("sales_order")
public class SalesOrder extends BaseEntity {
    private Long customerId;
    private LocalDate orderDate;
    /** 头级冗余：明细最早交期，真值在行 */
    private LocalDate deliveryDate;
    /** 账期天数，覆盖客户默认；NULL = 用客户账期（M38） */
    private Integer paymentDays;
    private BigDecimal totalAmount;

    /**
     * 价税模式（M146）：{@code INCLUSIVE} 价内（单价含税，默认）/ {@code EXCLUSIVE} 价外（单价不含税）。
     * <p>整张单一个口径；行上同样快照该值，出库/入库行继承订单行、退货行继承来源行，
     * 所以「同一张单一半价内一半价外」不可能出现。</p>
     */
    private String taxMode;
    private Long auditorId;
    private LocalDateTime auditTime;

    /**
     * 签单人（{@code sys_user.id}，M84/V80）：这单谁签的。
     * <p>生成应收时优先取它做快照；为空才回退客户归属。已出库的订单不允许改（应收已按原签单人定格）。
     */
    private Long salesmanId;

    /** 展示字段：签单人姓名（M84，回填不落库） */
    @TableField(exist = false)
    private String salesmanName;

    /** 来源销售报价单（M48，转单生成时写入） */
    private Long sourceQuotationId;
    /** 来源报价单号快照：报价单被删后仍可审计 */
    private String sourceQuotationNo;

    /** 展示字段：明细里最晚的承诺日（M28 由 MES 回写）；null 表示整单尚未承诺 */
    @TableField(exist = false)
    private LocalDate latestPromiseDate;

    /** 展示字段：承诺日晚于客户要求日的行数（销售一眼看出哪些单承诺拖延） */
    @TableField(exist = false)
    private Integer promiseLateCount;

    /** 展示字段（M29）：未交完且承诺日已过的行数——该追的就是这些 */
    @TableField(exist = false)
    private Integer promiseOverdueCount;

    /** 展示字段（M29）：上述逾期行里最大的逾期天数；0 表示无逾期 */
    @TableField(exist = false)
    private Integer promiseOverdueDays;
}
