package com.yichen.purchase.dto;

import lombok.Data;

import java.time.LocalDate;
import java.util.List;

/**
 * 采购入库单请求 DTO
 */
@Data
public class ReceiveRequest {
    private Long orderId;
    private Long warehouseId;
    private LocalDate receiveDate;
    private String remark;
    /** 入库明细：orderItemId + quantity（可部分入库） */
    private List<Item> items;

    @Data
    public static class Item {
        private Long orderItemId;
        private java.math.BigDecimal quantity;
        /** 入库批次（M16，可空：空则落 DEFAULT 桶，不启用批次管理的物料照旧） */
        private String batchNo;
        /** 序列号清单（M65）：逗号/换行分隔，仅 tracking=SERIAL 的物料使用，数量必须等于个数 */
        private String serialNos;
        /** 供应商批号（M16-C） */
        private String supplierBatchNo;
        /** 生产日期（M16-C）：只填它 + 保质期时，失效日期由批次档案推算 */
        private LocalDate productionDate;
        /** 失效日期（M16-C）：决定 FEFO 顺序，也决定过期后能否出库 */
        private LocalDate expiryDate;
        private String remark;
    }
}
