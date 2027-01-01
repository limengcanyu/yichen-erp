package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 应收/应付创建请求（由业务审核自动触发）
 */
@Data
public class ArapCreateRequest {
    private Long partnerId;
    private String bizType;
    private Long bizId;
    private String bizNo;
    private BigDecimal amount;
    private LocalDate dueDate;

    /**
     * 不含税金额（M144，可选）：只有采购入库这类价税分离过的业务才传。
     * <p>{@code amount} 仍是含税合计，结算/账龄/资金计划一律用它；net/tax 只落库供税额分析，
     * 不传就留 {@code null}（销售出库、期初等尚未做价税分离的链路）。
     */
    private BigDecimal netAmount;

    /** 税额（M144，可选）：{@code tax = amount − net}，与 {@link #netAmount} 成对出现 */
    private BigDecimal taxAmount;

    /**
     * 业务单据日期（出库日 / 入库日，M50）。
     * <p>调用方应传业务单据上的日期；为空时落 {@code LocalDate.now()}（补发/手工场景）。
     * 注意别传审核日期：账龄分档以它为准。
     */
    private LocalDate bizDate;

    /**
     * 业务员快照（M84）。
     * <p>可选：调用方取「订单签单人 → 客户归属」兜底后传进来；都没有就留 {@code null} = 未分派。
     * 取不到不许抛异常——归属是记账的附加信息，不该把出库业务拦死（坑 65）。
     */
    private Long salesmanId;

    private String remark;
}
