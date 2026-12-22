package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 库存期初单视图（M54）：明细 + 与总账存货科目的勾稽。
 */
@Data
public class StockOpeningView {

    private boolean exists;
    /** yyyy-MM */
    private String period;
    private LocalDate openingDate;
    private int lineCount;
    private BigDecimal totalQty = BigDecimal.ZERO;
    private BigDecimal totalAmount = BigDecimal.ZERO;
    /** 期初日之后是否已发生业务流水（>0 则期初不可重建） */
    private long laterTxCount;
    /** 期初凭证里 1403+1405 的借方净额；总账侧不可用时为 null */
    private BigDecimal glStockAmount;
    /** totalAmount − glStockAmount；任一侧不可用为 null */
    private BigDecimal difference;

    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private Long materialId;
        private String materialCode;
        private String materialName;
        private Long warehouseId;
        private String warehouseName;
        private String batchNo;
        private BigDecimal quantity;
        private BigDecimal price;
        private BigDecimal amount;
    }
}
