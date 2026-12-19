package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 开放平台请购单推送入参（MES 净需求 → ERP 采购申请）。
 * idempotencyKey 放请求体，天然被签名 bodyHash 覆盖，防篡改。
 */
@Data
public class RequisitionWriteRequest {

    private String idempotencyKey;

    /** MES 侧需求批次号，落 external_no，跨系统反查 */
    private String externalNo;

    private LocalDate requestDate;

    private String remark;

    private List<Line> lines;

    @Data
    public static class Line {
        private Long materialId;
        private BigDecimal quantity;
        /** 需求到货日（M24-F，可空）：MES 按 MRP 需求日传，MRP 回读在途时据此分档 */
        private LocalDate deliveryDate;
        /** 建议单价：MES 带物料采购价，可空（ERP 转单时取主数据价） */
        private BigDecimal price;
        private String remark;
    }
}
