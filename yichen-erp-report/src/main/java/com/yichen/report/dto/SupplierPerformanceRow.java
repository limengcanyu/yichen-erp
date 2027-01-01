package com.yichen.report.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 供应商绩效行（M137，设计见 {@code docs/supplier-performance-design.md}）。
 *
 * <p>三个维度各自的「分母」都刻意留了独立计数字段（`noDueRows` / `openRows` / `noAgreementRows`）：
 * 报表最容易骗人的地方就是把「没有数据」当成「表现良好」，把这些行数摆出来，用户才知道该去补什么主数据。</p>
 */
@Data
public class SupplierPerformanceRow {

    private Long supplierId;
    private String supplierCode;
    private String supplierName;

    // ---------------- 交付（设计 D3/D4/D5）

    /** 计入准时率的行数：期间内有入库、且订单行填了承诺交期 */
    private Integer dueRows;
    private Integer onTimeRows;
    private Integer lateRows;
    /** 准时率 = onTimeRows / dueRows；分母为 0 时为 null（不是 0） */
    private BigDecimal onTimeRate;
    /** 未填承诺交期的行数：不计入准时率（设计 D4） */
    private Integer noDueRows;
    /** 承诺交期落在区间内、至今一笔未收的行数：不计入准时率（未交 ≠ 逾期） */
    private Integer openRows;
    /** 交期已过、已收但不齐的行数（已计入 lateRows，这里单独提示） */
    private Integer partialLateRows;

    // ---------------- 价格（设计 D6）

    /** 有基准价的入库行数 */
    private Integer comparedRows;
    /** 没有协议基准价的入库行数：不进偏差分母 */
    private Integer noAgreementRows;
    /** 金额加权偏差率 = 实际金额 / 基准金额 − 1；正=买贵 */
    private BigDecimal deviationRate;
    private BigDecimal actualAmount;
    private BigDecimal baseAmount;

    // ---------------- 退货（设计 D7）

    private BigDecimal receiptAmount;
    private BigDecimal returnAmount;
    /** 退货率 = returnAmount / receiptAmount */
    private BigDecimal returnRate;

    // ---------------- 评分（设计 D8）

    private BigDecimal deliveryScore;
    private BigDecimal priceScore;
    private BigDecimal returnScore;
    /** 综合分；可用维度不足时按剩余权重归一（不把缺失当 0 分） */
    private BigDecimal totalScore;
    /** 等级 A(≥90) / B(≥80) / C(≥70) / D(<70) */
    private String grade;
    /** 缺失的维度：DELIVERY / PRICE / RETURN */
    private List<String> missingDims = new ArrayList<>();
    /** 有效入库行 < 5（设计 D10） */
    private Boolean sampleWarning;

    // ---------------- 下钻明细（设计 D11，最多 5 条）

    private List<SupplierLateRow> lateItems = new ArrayList<>();
    private List<SupplierDeviationRow> deviationItems = new ArrayList<>();
}
