package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;

/** 质检判定回写结果（M15） */
@Data
public class QualityReleaseResponse {

    /** 生成的库存状态转移单号；skipped=true 时为 null */
    private String bizNo;
    /** 实际转移方向，跳过时为 null */
    private String fromStatus;
    private String toStatus;
    /** 实际转移数量，跳过时为 0 */
    private BigDecimal quantity;
    /** 转入状态的结存数量 */
    private BigDecimal balanceQty;
    /** true 表示本次无需变动库存（已在目标状态 / 无入库流水 / 该状态已无可转量） */
    private boolean skipped;
    /** 跳过原因，供 MES 侧记进 outbox 的 last_error 便于运营核对 */
    private String reason;
    /** true 表示命中了同幂等键的历史结果 */
    private boolean idempotent;

    public static QualityReleaseResponse skipped(String reason) {
        QualityReleaseResponse resp = new QualityReleaseResponse();
        resp.setSkipped(true);
        resp.setReason(reason);
        resp.setQuantity(BigDecimal.ZERO);
        resp.setBalanceQty(BigDecimal.ZERO);
        return resp;
    }
}
