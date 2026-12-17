package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/**
 * 库存状态转移单创建请求：一张单一个方向，明细填「物料 + 仓库 + 批次 + 数量」
 */
@Data
public class StatusTransferRequest {

    /** UNRESTRICTED / QC / BLOCKED */
    private String fromStatus;
    private String toStatus;
    private String remark;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        private Long warehouseId;
        /** 批次（M16，可空）：空 = DEFAULT 桶。同一物料仓库的不同批次要拆成不同明细行 */
        private String batchNo;
        private BigDecimal quantity;
        private String remark;
    }
}
