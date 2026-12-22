package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 库存期初单请求（M54）：一次保存 = 全量重建，不提供「追加一行」。
 */
@Data
public class StockOpeningRequest {

    /** 启用期间 yyyy-MM（与期初凭证同一口径，期初日期 = 期间首日 − 1 天） */
    private String period;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private Long materialId;
        private Long warehouseId;
        /** 空 → DEFAULT（与既有库存口径一致） */
        private String batchNo;
        private BigDecimal quantity;
        /** 空 → 取 base_material.purchase_price；再空按 0 */
        private BigDecimal price;
    }
}
