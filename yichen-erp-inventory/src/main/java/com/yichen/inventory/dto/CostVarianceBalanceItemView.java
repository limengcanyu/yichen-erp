package com.yichen.inventory.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 5002 余额里的一段「非真实差异」（M127，设计 §4 D1）。
 *
 * <p>每段都必须能指到「是哪些单据造成的」和「怎么修」，否则用户看到的还是「一个数字配一句话」——
 * 与 M126 在制差异分层同一条纪律（AGENTS.md 坑 220）。
 */
@Data
public class CostVarianceBalanceItemView {

    /** 明细编码，前端按它挂修复入口 */
    public static final String RECEIPT_SPLIT_UNSPLIT = "RECEIPT_SPLIT_UNSPLIT";
    public static final String REVALUATION_VOUCHER_GAP = "REVALUATION_VOUCHER_GAP";
    public static final String SPLIT_FIX = "SPLIT_FIX";

    private String code;
    private String label;
    /** 对余额的贡献（带符号）：正数让余额更借、负数让余额更贷；几段之和 == 余额 − 理想余额 */
    private BigDecimal amount;
    /** PLUS / MINUS，前端选颜色用 */
    private String sign;
    /** 怎么修：一段能直接照做的话 */
    private String hint;
}
