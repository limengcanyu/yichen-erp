package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;

/**
 * 销售毛利维度行（M140）。
 *
 * <p>{@code dimKey} 是维度值本身（客户 id / 物料 id / 业务员 id / 价格来源码），前端下钻时原样带回；
 * {@code dimCode} / {@code dimName} 只用于显示——业务员与价格来源没有编码，两者都填同一份文本。</p>
 *
 * <p>三个「不算进比率」的计数刻意各自独立（与 M137 供应商绩效同一条原则：报表最容易骗人的地方
 * 就是把「没有数据」当成「表现良好」）：</p>
 * <ul>
 *   <li>{@code costMissingLines}：成本查不到的行数（出库行 cost 两段兜底都拿不到）</li>
 *   <li>{@code unassignedLines}：业务员未分派的行数（应收 salesman_id 为 NULL）</li>
 *   <li>{@code zeroRevenueLines}：收入为 0 的行数（赠品/零价补发，毛利率无定义）</li>
 * </ul>
 */
@Data
public class SalesGrossMarginRow {

    /** 维度标识：CUSTOMER / MATERIAL / SALESMAN / PRICE_SOURCE */
    private String dimension;
    private String dimKey;
    private String dimCode;
    private String dimName;

    /** 参与统计的行数（出库行 + 退货行，退货行也算一条） */
    private Integer lineCount;
    private BigDecimal qty;

    private BigDecimal revenue;
    private BigDecimal cost;
    /** 毛利额 = revenue − cost */
    private BigDecimal grossAmount;
    /** 毛利率（%）= grossAmount / revenue × 100；revenue ≤ 0 时为 null（不是 0） */
    private BigDecimal grossMarginRate;

    /** 缺成本行数（按 0 计入成本，毛利被高估） */
    private Integer costMissingLines;
    /** 缺成本行对应的收入：页面用来提示「这部分毛利不可信」 */
    private BigDecimal costMissingRevenue;
    private Integer unassignedLines;
    private Integer zeroRevenueLines;
}
