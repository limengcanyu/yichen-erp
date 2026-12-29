package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 开放平台委外收货（M120）：MES 把外协厂送回的数量交给 ERP 收货。
 *
 * <p>定位键是 {@code bizNo}（SC…，与发料一致，与查询接口的 externalNo 刻意不对称）。
 * 成品行按 {@code materialId} 匹配，不暴露 ERP 内部 {@code itemId}——跨系统传内部 id，单据重建后必然失配。</p>
 */
@Data
public class SubcontractReceiptWriteRequest {

    /** 幂等键：4-128 位字母数字及 _.:-，同键不同体报 40001 */
    private String idempotencyKey;

    /** 收货日期，空则取当天 */
    private LocalDate receiptDate;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        /** 成品物料（委外单的成品行） */
        private Long materialId;
        /** 兜底：一张单将来若同物料多行时用它定位（本期 MES 只建一行，必填校验放行空值） */
        private Integer itemLineNo;
        private BigDecimal quantity;
        private String batchNo;
        private String serialNos;
    }
}
