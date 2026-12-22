package com.yichen.finance.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 资产负债表行：扁平结构，前端按 section 分栏渲染。
 * <p>
 * level = 1 表示大类标题或合计行，level = 2 表示明细行；
 * total = true 的只有「资产合计 / 负债合计 / 所有者权益合计 / 负债和所有者权益合计」四行。
 */
@Data
public class BalanceSheetRow {
    /** ASSET / LIABILITY / EQUITY */
    private String section;
    /**
     * 展示分组（M53）：CURRENT / NON_CURRENT / EQUITY。
     * <p>
     * <b>只用于前端插入「流动资产 / 非流动资产 / 流动负债 / 非流动负债」这类分组标题</b>，
     * 不参与任何金额计算——方向与合计一律看 {@link #section}。
     * 拿它做计算会让「明细行之和」与「分类合计」错位（M53 设计 D3）。
     */
    private String subSection;
    private Integer level;
    private String name;
    /** 明细行由哪些科目组成，如 "1001,1002"（仅明细行有值，方便核对） */
    private String codes;
    /** 期末余额（截至 date） */
    private BigDecimal endAmount;
    /** 年初余额（截至上年 12-31） */
    private BigDecimal beginAmount;
    /** 小计行（当前模板未用，保留给「流动资产」这类分组） */
    private Boolean summary;
    private Boolean total;
}
