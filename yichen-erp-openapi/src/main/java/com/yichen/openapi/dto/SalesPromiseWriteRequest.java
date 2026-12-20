package com.yichen.openapi.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * 销售承诺日写请求（M28）：MES 交期承诺算出「能交的日子」后回写到销售订单行。
 *
 * <p>幂等键放 body —— 与既有四个写接口一致，让它天然被 SHA256(BODY) 纳入签名防篡改。
 */
@Data
public class SalesPromiseWriteRequest {

    /** 幂等键：4-128 位字母数字及 _.:- */
    private String idempotencyKey;

    /** 承诺行，最多 50 条 */
    private List<Line> items;

    @Data
    public static class Line {

        /** 销售订单明细 id（= open-items 返回的 itemId） */
        private Long itemId;

        /** 承诺交货日，格式 yyyy-MM-dd，不得早于今天 */
        private LocalDate promisedDate;
    }
}
