package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 库存流水的成本视图（M21-A）：给 MES 回填「发料/退料/报废到底花了多少钱」。
 *
 * 统一成正数口径：出库流水在库里是 quantity 负数、cost_amount 正数（既有约定），
 * 这里 quantity 取绝对值并用 direction 表示方向，调用方不用自己判符号。
 */
@Data
public class InventoryCostView {

    /** 流水上的业务单号：MES 发料单号 = outbound 请求的 externalNo */
    private String bizNo;

    private Long materialId;

    private Long warehouseId;

    private String batchNo;

    /** 正数 */
    private BigDecimal quantity;

    /** IN / OUT */
    private String direction;

    /** 单位成本 = costAmount / quantity（数量为 0 给 0） */
    private BigDecimal unitCost;

    /** 成本总额（正数） */
    private BigDecimal costAmount;

    private LocalDateTime transTime;
}
