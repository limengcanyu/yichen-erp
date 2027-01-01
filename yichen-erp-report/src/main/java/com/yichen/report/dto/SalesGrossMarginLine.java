package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 销售毛利取数的行级形状（M140）：出库行与退货行统一映射到这里，聚合在 Service 侧做。
 *
 * <p>四个维度一起返回而不是在 SQL 里 {@code GROUP BY}：一次查询就能支撑任意维度切换，
 * 避免为每个维度写一条 SQL（拼 {@code ${dimension}} 是注入面，写四条又是一致性债）。</p>
 *
 * <p>维度名称跟着行一起带回来（SQL 里 join 主数据），因为 {@code yichen-erp-report} 不依赖
 * {@code sales} / {@code system} 模块，Service 里没有客户/物料/用户的 mapper 可用。</p>
 *
 * <p>退货行的 {@code qty/revenue/cost} 在 SQL 里已经是负数，聚合时直接相加即可。</p>
 */
@Data
public class SalesGrossMarginLine {

    private Long docId;
    private String docNo;
    private LocalDate bizDate;

    private Long customerId;
    private String customerCode;
    private String customerName;

    private Long materialId;
    private String materialCode;
    private String materialName;

    /** 业务员快照（M84 D4）：取 fin_receivable.salesman_id，NULL = 未分派 */
    private Long salesmanId;
    private String salesmanName;

    /** 价格来源（M135 D6）：AGREEMENT / MATERIAL / MANUAL / NONE，历史行 NULL */
    private String priceSource;

    private BigDecimal qty;
    private BigDecimal revenue;
    /**
     * 成本。出库行：{@code cost_amount}，为空时按库存流水兜底；兜底也查不到时为 {@code null} =
     * 「不知道」（计入 costMissing，不能当 0）。退货行：审核时已算过，0 就是真 0。
     */
    private BigDecimal cost;
}
