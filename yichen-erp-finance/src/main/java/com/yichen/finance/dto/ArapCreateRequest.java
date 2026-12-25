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
