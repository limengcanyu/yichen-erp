package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 调拨单创建请求
 */
@Data
public class TransferRequest {

    private Long fromWarehouseId;
    private Long toWarehouseId;
    private LocalDate transferDate;
    private List<Item> items;

    @Data
    public static class Item {
        private Long materialId;
        /** 调拨批次（M16-B）：空 = 源仓 FIFO 分配，按分配结果逐批入目标仓 */
        private String batchNo;
        private BigDecimal quantity;
        private String remark;
    }
}
