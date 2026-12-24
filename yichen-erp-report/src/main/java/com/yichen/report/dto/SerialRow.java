package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 序列号反查结果行（M71）：`search` 与 `by-doc` 共用。
 *
 * <p>两组字段的语义必须分清（D15）：
 * <ul>
 *   <li>{@code doc*} —— <b>本单动作</b>：这张单据对这号做了什么（只有 {@code by-doc} 填）；</li>
 *   <li>{@code last*} —— <b>全局现状</b>：这号最后一次动是什么（两个维度都填）。</li>
 * </ul>
 * 一张出库单 3 件、其中 1 件已退货：`last*` 显示退货（现状），`doc*` 仍显示出库（本单动作）。
 * 只给一组就会误读。</p>
 */
@Data
public class SerialRow {

    private String serialNo;
    private Long materialId;
    private String materialCode;
    private String materialName;

    /** 派生状态码，见 {@code SerialStatusDeriver} */
    private String status;
    private String statusName;
    private String inspectionStatus;

    private BigDecimal onHandQty;
    /** 在库仓库名（多仓时以「、」连接） */
    private String onHandWarehouse;

    private String lastTransType;
    private String lastTransTypeName;
    private LocalDateTime lastTime;
    private String lastDocNo;
    private String lastWarehouse;

    /** 以下五个只有 `by-doc` 填（`search` 为 null） */
    private String docTransType;
    private String docTransTypeName;
    private BigDecimal docQuantity;
    /** IN / OUT，按流水类型白名单给，不看数量符号 */
    private String docDirection;
    /** 客户或供应商名（出库单给客户、收货单给供应商，其余单据为空） */
    private String docPartnerName;
}
