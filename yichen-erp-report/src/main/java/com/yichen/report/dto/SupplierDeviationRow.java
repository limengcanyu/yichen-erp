package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 价格偏差明细行（M137）：这行入库价 vs 当时该生效的协议价。
 *
 * <p>口径见设计 D6：基准价优先取订单行的 `agreement_price` 快照，快照为空才用协议表按入库日回查，
 * 两者都没有的行不会出现在这里（它们单独计进 `noAgreementRows`）。</p>
 */
@Data
public class SupplierDeviationRow {

    /** 入库单号 */
    private String receiveDocNo;
    private LocalDate receiveDate;
    private String materialCode;
    private String materialName;
    private BigDecimal quantity;
    private BigDecimal price;
    /** 基准价：快照优先，其次协议表按入库日命中 */
    private BigDecimal agreementPrice;
    /** 偏差率 = 入库价 / 协议价 − 1（正=买贵了） */
    private BigDecimal deviationRate;
    /** AGREEMENT_SNAPSHOT 订单行快照 / AGREEMENT_TABLE 协议表回查 */
    private String baseSource;
}
