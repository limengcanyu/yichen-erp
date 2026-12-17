package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 盘点单创建请求：只填实盘数量，账面数量由后端快照
 */
@Data
public class CheckRequest {

    private Long warehouseId;
    private LocalDate checkDate;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        /** 盘点批次（M16-B）：空 = DEFAULT 桶；物料有真实批次时必须明确批次，否则账面读成 0 */
        private String batchNo;
        private BigDecimal realQty;
        private String remark;
    }
}
