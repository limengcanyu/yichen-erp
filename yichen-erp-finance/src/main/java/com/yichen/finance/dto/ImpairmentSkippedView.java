package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 未参与计提的物料（M73 D5）。
 * <p>「取不到估计售价」<b>不等于</b>「一文不值」。把它当 NRV=0 会把该物料全额打进减值损失，
 * 而每一行看起来都算对了——这是本模块最危险的一种错，所以必须单独列出来让人补主数据。
 */
@Data
public class ImpairmentSkippedView {

    /** 跳过原因：NO_SALE_PRICE（四级取价链全部取不到）/ NO_STOCK（期末结存数量 <= 0） */
    public static final String REASON_NO_SALE_PRICE = "NO_SALE_PRICE";
    public static final String REASON_NO_STOCK = "NO_STOCK";

    private Long materialId;
    private String materialCode;
    private String materialName;
    private BigDecimal qty;
    private BigDecimal costAmount;
    private String reason;
}
