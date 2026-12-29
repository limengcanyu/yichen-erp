package com.yichen.purchase.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** 发料 / 收货 / 退料记录（M60）：三个子单据共用一种视图，用 docType 区分 */
@Data
public class SubcontractDocView {

    public static final String TYPE_ISSUE = "ISSUE";
    public static final String TYPE_RECEIPT = "RECEIPT";
    public static final String TYPE_RETURN = "RETURN";

    private Long id;
    /** ISSUE 发料 / RECEIPT 收货 / RETURN 退料 */
    private String docType;
    private String docNo;
    private LocalDate bizDate;
    private BigDecimal amount;

    /** 收货单专用（M120）：本次收走的我方供料成本 */
    private BigDecimal componentCostAmount;
    /** 收货单专用（M120）：本次加工费 = 数量 × 单价 */
    private BigDecimal processingAmount;
    private String voucherNo;
    private List<Line> lines = new ArrayList<>();

    @Data
    public static class Line {
        private String materialCode;
        private String materialName;
        private String batchNo;
        private BigDecimal quantity;
        private BigDecimal amount;
        private BigDecimal unitCost;
    }
}
