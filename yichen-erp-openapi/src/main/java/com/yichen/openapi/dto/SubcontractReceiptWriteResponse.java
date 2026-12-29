package com.yichen.openapi.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 委外收货回执（M120）。
 *
 * <p>三个金额来自 ERP 的权威计算，MES 不再重算：{@code componentCostAmount} 是本次收走的我方供料成本
 * （按已发料金额比例摊、末次收货吸尾差），{@code processingAmount = 数量 × 加工费单价}，
 * {@code totalAmount} 是二者之和（也就是成品入库的单位成本 × 数量）。</p>
 */
@Data
public class SubcontractReceiptWriteResponse {

    private String bizNo;
    private String externalNo;
    /** 本次收货单号（SCR…） */
    private String receiptNo;
    private Integer postedLines;
    private BigDecimal componentCostAmount;
    private BigDecimal processingAmount;
    private BigDecimal totalAmount;
    /** 收货后每行的待收量（MES 直接展示，不再自己减） */
    private List<ItemPending> itemPending = new ArrayList<>();
    private boolean idempotent;

    @Data
    public static class ItemPending {
        private Long materialId;
        private String materialCode;
        private BigDecimal quantity;
        private BigDecimal receivedQty;
        private BigDecimal pendingQty;
    }
}
