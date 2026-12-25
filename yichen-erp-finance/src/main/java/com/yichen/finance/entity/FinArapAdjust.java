package com.yichen.finance.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.yichen.common.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 往来金额冲减流水（M83）。
 *
 * <p>为什么需要它（{@code docs/arap-statement-design.md} D1）：{@code fin_receivable.amount} /
 * {@code fin_payable.amount} <b>没有历史版本</b>——销售退货走 {@link com.yichen.finance.service.ArapService#reduceReceivable}
 * 把原单金额原地改小，不留结构化痕迹。于是「9 月问 6 月的期初余额」时只能拿今天的金额算，
 * 客户一退货历史期初就变小、本期发生额也跟着消失。</p>
 *
 * <p>三类往来事件里只有「冲减」不可重建（发生与核销都能从 {@code biz_date} + {@code fin_settlement}
 * 时点重放出来），所以这张表<b>只记冲减</b>，不建全量往来台账。</p>
 *
 * <p>{@code doc_no} / {@code status} 恒为 null，仅为 BaseEntity 列对齐（坑 15）。</p>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("fin_arap_adjust")
public class FinArapAdjust extends BaseEntity {

    /** arap_type：应收（对应 fin_receivable） */
    public static final String TYPE_RECEIVABLE = "RECEIVABLE";
    /** arap_type：应付（对应 fin_payable） */
    public static final String TYPE_PAYABLE = "PAYABLE";

    /** RECEIVABLE / PAYABLE，与账龄表的 type 同枚举值 */
    private String arapType;

    /** 被冲减的 fin_receivable.id / fin_payable.id */
    private Long targetId;

    /** 冗余：被冲减单据的业务类型（SALES_DELIVERY / PURCHASE_RECEIVE） */
    private String targetBizType;

    /** 冗余：被冲减单据号（出库单 / 入库单） */
    private String targetBizNo;

    /** 往来单位 id（客户或供应商） */
    private Long partnerId;

    /** 正数 = 减少额（设计 D4：永不出现负数） */
    private BigDecimal amount;

    /** 冲减发生日 = 退货单业务日期；对账单按它落期间，不能用 created_time */
    private LocalDate adjustDate;

    /** 来源单据类型：SALES_RETURN / PURCHASE_RETURN */
    private String bizType;

    /** 来源单据 id（退货单） */
    private Long bizId;

    /** 来源单据号（退货单号） */
    private String bizNo;
}
